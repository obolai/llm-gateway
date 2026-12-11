package llm.control.meter;

import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

import java.io.IOException;
import java.net.ServerSocket;
import java.util.List;

/**
 * One redis:7 per test JVM (docker required). Ryuk tears it down on exit.
 * The host port is pinned, not published dynamically: a container that is
 * stopped and started again must rebind where it already was, the way a
 * real deployment's address survives a restart.
 */
public final class TestRedis {

    private static final int HOST_PORT = freePort();

    public static final GenericContainer<?> REDIS =
            new GenericContainer<>(DockerImageName.parse("redis:7")).withExposedPorts(6379);

    static {
        REDIS.setPortBindings(List.of(HOST_PORT + ":6379"));
        REDIS.start();
    }

    private TestRedis() {
    }

    /** A reader on its own connection: the reader is single-connection, so concurrent users each take one. */
    public static StreamRedisReader reader() {
        return new StreamRedisReader(REDIS.getHost(), HOST_PORT);
    }

    private static int freePort() {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (IOException e) {
            throw new IllegalStateException("no free host port for the redis container", e);
        }
    }
}
