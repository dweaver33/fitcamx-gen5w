package fitcamx.app;

import java.io.IOException;

/** Worker-thread byte progress. Throw to stop without committing a partial copy. */
interface SyncProgress {
    void update(long done, long total) throws IOException;
}
