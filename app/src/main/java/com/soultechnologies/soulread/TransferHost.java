package com.soultechnologies.soulread;

/**
 * A transfer that outlives the screen it was started from.
 *
 * The job itself runs on the activity's worker thread, and the foreground service keeps the
 * process alive while it runs. When the screen goes away in the middle of a transfer the drive
 * must NOT be released under the writer, so the activity detaches instead of closing, and
 * whoever finishes the job releases the drive.
 */
final class TransferHost {

    private static volatile boolean running;
    private static volatile boolean detached;

    private TransferHost() {
    }

    static boolean isRunning() {
        return running;
    }

    static void begin() {
        running = true;
        detached = false;
    }

    /** The screen is gone: the job now owns the drive and must release it when it ends. */
    static void detach() {
        if (running) {
            detached = true;
        }
    }

    /**
     * Ends the transfer. Returns true when nobody is left to release the drive, so the caller
     * (on the worker thread) should close it.
     */
    static boolean end() {
        boolean close = running && detached;
        running = false;
        detached = false;
        return close;
    }
}
