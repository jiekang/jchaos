package jchaos.git;

import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * The one in-process lock that serialises every operation that mutates {@code mirror.git} (architecture 9): fetch,
 * {@code worktree add}, {@code worktree prune}, {@code fsck}, ref and object creation, and the fetch of verified agent
 * commits from an intake repository. Read-only commands do not take it. It is reentrant, so a locked operation can call
 * another one.
 */
public final class MirrorLock {

    private final ReentrantLock lock = new ReentrantLock();

    public <T> T with(Supplier<T> action) {
        lock.lock();
        try {
            return action.get();
        } finally {
            lock.unlock();
        }
    }

    public void run(Runnable action) {
        with(() -> {
            action.run();
            return null;
        });
    }
}
