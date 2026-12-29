package lab;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;

/** Simulated downstream: persists the value and fence in one forced record. */
final class FencedDestination implements AutoCloseable {
    private final Store store;
    FencedDestination(Path path, Clock clock) throws IOException { store = new Store(path, clock); }
    boolean write(String key, long fence, String value) throws IOException { return store.writeFenced(key, fence, value); }
    String read(String key) { return store.readFenced(key); }
    @Override public void close() throws IOException { store.close(); }
}
