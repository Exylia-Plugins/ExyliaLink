package net.exylia.link.reward;

import com.google.gson.JsonObject;
import net.exylia.link.LinkCore;
import net.exylia.link.gateway.Frames;
import net.exylia.link.platform.Platform;
import net.exylia.link.store.GrantJournal;
import org.jetbrains.annotations.NotNull;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * {@code reward.deliver}: commands run once per grant id, however often the gateway sends it.
 *
 * <p>Delivery is at-least-once and effects exactly-once: every grant run here is recorded in the
 * {@link GrantJournal} (on disk before the ack), and a recorded grant is acked {@code DELIVERED}
 * again without running. On a proxy the commands are the proxy's console commands: the gateway
 * sends a proxy only the grants of rules that run on the proxy.
 */
public final class Rewards {

    private final LinkCore plugin;
    private final GrantJournal journal;
    /** Grants between their frame and their ack here: a resend meanwhile is dropped, the first one acks. */
    private final Set<String> inFlight = ConcurrentHashMap.newKeySet();
    /** Grants whose commands started and that are not in the journal yet. */
    private final Set<String> unrecorded = ConcurrentHashMap.newKeySet();
    private volatile boolean closed;

    public Rewards(@NotNull LinkCore plugin, @NotNull GrantJournal journal) {
        this.plugin = plugin;
        this.journal = journal;
    }

    public int pending() {
        return inFlight.size();
    }

    public void deliver(@NotNull JsonObject frame) {
        Delivery.Grant grant;
        try {
            grant = Delivery.parse(frame);
        } catch (Delivery.Invalid invalid) {
            String grantId = Frames.string(frame, "grantId");
            plugin.warn("A reward.deliver frame was refused: " + invalid.getMessage());
            if (!grantId.isEmpty() && grantId.length() <= 64) {
                plugin.connection().send(Frames.failed(grantId, "internal", invalid.getMessage()));
            }
            return;
        }
        if (!inFlight.add(grant.grantId())) {
            return;
        }
        boolean online = plugin.platform().player(grant.uuid()).isPresent();
        switch (Delivery.decide(journal.contains(grant.grantId()), grant.expiresAt(), System.currentTimeMillis(),
                grant.requireOnline(), online)) {
            case DUPLICATE -> done(grant, Frames.delivered(grant.grantId()));
            case EXPIRED -> done(grant, Frames.failed(grant.grantId(), "expired", "Received after it expired"));
            case OFFLINE -> done(grant, Frames.failed(grant.grantId(), "player_offline",
                    grant.name() + " is not online on " + plugin.serverId()));
            case RUN -> plugin.platform().global(() -> run(grant));
        }
    }

    /** On the global thread (the main thread off Folia, any thread on a proxy), as console, in order. */
    private void run(Delivery.Grant grant) {
        Optional<String> current = plugin.platform().online().stream()
                .filter(player -> player.uuid().equals(grant.uuid())).map(Platform.Online::name).findFirst();
        if (grant.requireOnline() && current.isEmpty()) {
            // Left while this waited for its thread: nothing ran, so it comes back on their next join.
            done(grant, Frames.failed(grant.grantId(), "player_offline",
                    grant.name() + " left " + plugin.serverId() + " before it ran"));
            return;
        }
        String name = current.orElse(grant.name());
        if (!Delivery.namesOnePlayer(name)) {
            plugin.warn("Reward " + grant.grantId() + " was refused: '" + name + "' would name every player in a command.");
            done(grant, Frames.failed(grant.grantId(), "internal", "The player's name cannot be used in a command"));
            return;
        }
        List<String> commands = grant.expanded(name);
        unrecorded.add(grant.grantId());
        if (closed && unrecorded.remove(grant.grantId())) {
            // Nothing could record it any more: left unanswered, the gateway sends it again.
            return;
        }
        for (String command : commands) {
            try {
                if (!plugin.platform().dispatch(command)) {
                    plugin.warn("Reward " + grant.grantId() + ": unknown command '" + command + "'");
                }
            } catch (RuntimeException failure) {
                // Another plugin's error: the rest still run, and the grant still counts as run.
                plugin.warn("Reward " + grant.grantId() + ": '" + command + "' failed: " + failure);
            }
        }
        plugin.scheduler().async(() -> {
            record(grant.grantId());
            done(grant, Frames.delivered(grant.grantId()));
        });
    }

    private synchronized void record(String grantId) {
        if (!unrecorded.remove(grantId)) {
            return;
        }
        try {
            journal.record(grantId);
        } catch (Exception failure) {
            plugin.warn("Reward " + grantId + " ran but could not be recorded: " + failure.getMessage());
        }
    }

    /** On disable: grants that ran are recorded now, or the gateway's resend would run them again. */
    public synchronized void close() {
        closed = true;
        List.copyOf(unrecorded).forEach(this::record);
    }

    private void done(Delivery.Grant grant, String ack) {
        inFlight.remove(grant.grantId());
        plugin.connection().send(ack);
    }
}
