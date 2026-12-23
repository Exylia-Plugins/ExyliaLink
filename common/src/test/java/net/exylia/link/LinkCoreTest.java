package net.exylia.link;

import net.exylia.link.gateway.Frames;
import net.exylia.link.link.LinkCache;
import net.exylia.link.platform.Platform;
import net.exylia.link.platform.Sender;
import net.exylia.link.store.GrantJournal;
import net.exylia.link.store.NetworkStore;
import net.exylia.link.text.Text;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Predicate;
import java.util.logging.Level;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The core on a fake platform. Nothing leaves this machine: no network is linked, or it is a local socket. */
class LinkCoreTest {

    private static final UUID NOTCH = UUID.fromString("069a79f4-44e9-4726-a5be-fca90e38aaf5");
    private static final String GRANT = "{\"t\":\"reward.deliver\",\"grantId\":\"rg_1\",\"uuid\":\"" + NOTCH
            + "\",\"name\":\"Notch\",\"commands\":[\"give {player} diamond 5\"],\"requireOnline\":true}";

    @TempDir
    Path folder;

    private final Fake platform = new Fake();
    private final LinkCore core = new LinkCore(platform);

    @AfterEach
    void stop() {
        core.disable();
    }

    @Test
    void aGrantThatRanAsTheServerStoppedIsRecorded() throws Exception {
        platform.online = true;
        // Stops before the write that follows the commands, which used to be dropped with its thread.
        platform.dispatch = command -> {
            core.disable();
            return true;
        };
        core.enable(null);
        core.rewards().deliver(Frames.parse(GRANT));
        try {
            platform.queued.remove().run();
        } catch (RejectedExecutionException stopped) {
            // The scheduler is gone, as on a real stop.
        }

        try (GrantJournal reopened = new GrantJournal(folder.resolve("grants.log"))) {
            assertTrue(reopened.contains("rg_1"), "or the gateway's resend would run it again");
        }
    }

    @Test
    void aPlayerWhoLeftBeforeTheGrantRanGetsItLater() throws Exception {
        platform.online = true;
        List<String> ran = new ArrayList<>();
        platform.dispatch = ran::add;
        core.enable(null);
        core.rewards().deliver(Frames.parse(GRANT));
        platform.online = false;
        platform.queued.remove().run();

        assertEquals(List.of(), ran);
        assertEquals(0, core.rewards().pending());
        core.disable();
        try (GrantJournal reopened = new GrantJournal(folder.resolve("grants.log"))) {
            assertFalse(reopened.contains("rg_1"));
        }
    }

    @Test
    void leavingTheNetworkForgetsWhatItSaid() throws Exception {
        core.enable(null);
        core.cache().apply(NOTCH, new LinkCache.Status(true, "1", "notch", false));
        core.networkState(true);
        core.networkLeft();
        assertFalse(core.cache().isLinked(NOTCH));
        assertTrue(core.talksToPlayers());
    }

    @Test
    void aGatewayThatNeverAnswersDoesNotHoldTheServersThreads() throws Exception {
        try (ServerSocket silent = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            silent.setSoTimeout(10_000);
            Files.writeString(folder.resolve("config.yml"),
                    "server-id: test\nauto-update: false\ngateway-url: http://127.0.0.1:" + silent.getLocalPort() + "\n");
            new NetworkStore(folder.resolve("network.dat")).save(new NetworkStore.Network("fake", "w", "Test", 1L));
            core.enable(null);
            try (Socket registering = silent.accept()) {
                // The registration is waiting for its answer: a join must go through meanwhile.
                assertTimeoutPreemptively(Duration.ofSeconds(3), () -> core.joined(NOTCH, "Notch", null));
            }
        }
    }

    private final class Fake implements Platform {
        final Queue<Runnable> queued = new ArrayDeque<>();
        volatile boolean online;
        Predicate<String> dispatch = command -> true;

        @Override
        public String kind() {
            return "backend";
        }

        @Override
        public String platform() {
            return "paper";
        }

        @Override
        public String version() {
            return "1.21.4";
        }

        @Override
        public Path dataFolder() {
            return folder;
        }

        @Override
        public void log(Level level, String message) {
        }

        @Override
        public Collection<Online> online() {
            return online ? List.of(new Online(NOTCH, "Notch", null)) : List.of();
        }

        @Override
        public Optional<Sender> player(UUID uuid) {
            return online ? Optional.of(console()) : Optional.empty();
        }

        @Override
        public Sender console() {
            return new Sender() {
                @Override
                public UUID uuid() {
                    return null;
                }

                @Override
                public String name() {
                    return "Console";
                }

                @Override
                public boolean hasPermission(String permission) {
                    return true;
                }

                @Override
                public void send(Text.Line line) {
                }
            };
        }

        @Override
        public CompletableFuture<Optional<Online>> resolve(String name) {
            return CompletableFuture.completedFuture(Optional.empty());
        }

        @Override
        public void global(Runnable task) {
            queued.add(task);
        }

        @Override
        public boolean dispatch(String command) {
            return dispatch.test(command);
        }

        @Override
        public boolean luckPerms() {
            return false;
        }

        @Override
        public Object handle() {
            return this;
        }
    }
}
