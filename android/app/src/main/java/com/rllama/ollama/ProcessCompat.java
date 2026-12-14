package com.rllama.ollama;

import android.os.SystemClock;

final class ProcessCompat {

    private ProcessCompat() {
    }

    static boolean isAlive(Process process) {
        if (process == null) {
            return false;
        }

        try {
            process.exitValue();
            return false;
        } catch (IllegalThreadStateException e) {
            return true;
        }
    }

    static boolean waitFor(Process process, long timeoutMs)
            throws InterruptedException {

        long deadline = SystemClock.elapsedRealtime() + timeoutMs;

        while (isAlive(process)) {
            long remaining = deadline - SystemClock.elapsedRealtime();

            if (remaining <= 0) {
                return false;
            }

            Thread.sleep(Math.min(25, remaining));
        }

        return true;
    }
}
