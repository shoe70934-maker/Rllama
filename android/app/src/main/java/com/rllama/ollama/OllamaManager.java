
package com.rllama.ollama;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import java.io.BufferedReader;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

public final class OllamaManager {
    public static final String HOST = "127.0.0.1";
    public static final String BIND_HOST = "0.0.0.0";
    public static final int PORT = 11434;

    private static final int MAX_LOG_LINES = 2000;
    private static final long STARTUP_TIMEOUT_MS = 120_000;
    private static final long READY_POLL_MS = 500;

    public enum State {
        STOPPED,
        STARTING,
        RUNNING,
        FAILED
    }

    public interface Listener {
        void onStateChanged(State state, String detail);
        void onLogLine(String line);
    }

    public interface OutputSink {
        void onLine(String line);

        default void onProcess(Process process) {
        }

        default boolean isCancelled() {
            return false;
        }
    }

    private static OllamaManager instance;

    private final Context app;
    private final Handler main = new Handler(Looper.getMainLooper());

    private final List<Listener> listeners =
            new CopyOnWriteArrayList<>();

    private final ArrayDeque<String> logBuffer = new ArrayDeque<>();

    private Process serveProcess;

    private volatile State state = State.STOPPED;
    private volatile String detail = "not running";

    private boolean startScheduled;
    private boolean stopInProgress;
    private long lifecycleGeneration;

    private OllamaManager(Context context) {
        app = context.getApplicationContext();
    }

    public static synchronized OllamaManager get(Context context) {
        if (instance == null) {
            instance = new OllamaManager(context);
        }
        return instance;
    }

    public State state() {
        return state;
    }

    public String detail() {
        return detail;
    }

    public boolean isRunning() {
        return state == State.RUNNING;
    }

    public synchronized void addListener(Listener listener) {
        if (listener != null && !listeners.contains(listener)) {
            listeners.add(listener);
        }
    }

    public synchronized void removeListener(Listener listener) {
        listeners.remove(listener);
    }

    public List<String> logs() {
        synchronized (logBuffer) {
            return new ArrayList<>(logBuffer);
        }
    }

    // ---------------------------------------------------------------
    // Server lifecycle
    // ---------------------------------------------------------------

    public synchronized void start() {
        if (stopInProgress
                || startScheduled
                || state == State.STARTING
                || state == State.RUNNING) {
            return;
        }

        final long generation = ++lifecycleGeneration;

        startScheduled = true;
        setState(State.STARTING, "starting Ollama serve");

        Thread thread = new Thread(() -> {
            try {
                startBlocking(generation);
            } catch (Throwable t) {
                setStateForGeneration(
                        generation,
                        State.FAILED,
                        "could not start Ollama: " + describeThrowable(t));
            } finally {
                synchronized (OllamaManager.this) {
                    if (lifecycleGeneration == generation) {
                        startScheduled = false;
                    }
                }
            }
        }, "ollama-start");

        thread.setDaemon(true);
        thread.start();
    }

    private boolean isCurrentGeneration(long generation) {
        synchronized (this) {
            return lifecycleGeneration == generation;
        }
    }

    private void setStateForGeneration(
            long generation,
            State newState,
            String newDetail) {

        synchronized (this) {
            if (lifecycleGeneration != generation) {
                return;
            }

            setState(newState, newDetail);
        }
    }

    private void startBlocking(long generation) {
        if (!isCurrentGeneration(generation)) {
            return;
        }

        if (isServerUp(PORT)) {
            setStateForGeneration(
                    generation,
                    State.RUNNING,
                    "an Ollama server is already listening on " + address());
            return;
        }

        if (!isCurrentGeneration(generation)) {
            return;
        }

        if (!NativePayload.hasOllama(app)) {
            setStateForGeneration(
                    generation,
                    State.FAILED,
                    "native payload missing; run scripts/build_android.sh");
            return;
        }

        final File binary;

        try {
            binary = NativePayload.ollamaBinary(app);

            if (!NativePayload.ensureExecutable(binary)) {
                throw new IOException(
                        "Ollama binary is not executable: "
                                + binary.getAbsolutePath());
            }

            File llama = NativePayload.llamaServerBinary(app);

            if (!NativePayload.ensureExecutable(llama)) {
                throw new IOException(
                        "llama-server binary is not executable: "
                                + llama.getAbsolutePath());
            }

        } catch (Throwable t) {
            setStateForGeneration(
                    generation,
                    State.FAILED,
                    "payload not usable: " + describeThrowable(t));

            appendLog("[app] " + NativePayload.describe(app));
            return;
        }

        if (!isCurrentGeneration(generation)) {
            return;
        }

        final Process process;

        try {
            Map<String, String> env = NativePayload.environment(app);

            appendLog("[app] executable: " + binary.getAbsolutePath());
            appendLog("[app] LD_LIBRARY_PATH: "
                    + env.get("LD_LIBRARY_PATH"));
            appendLog("[app] HOME: " + env.get("HOME"));

            process = newProcess(
                    new String[]{
                            binary.getAbsolutePath(),
                            "serve"
                    },
                    "OLLAMA_HOST",
                    BIND_HOST + ":" + PORT);

        } catch (Throwable t) {
            setStateForGeneration(
                    generation,
                    State.FAILED,
                    "could not launch Ollama: " + describeThrowable(t));
            return;
        }

        synchronized (this) {
            if (lifecycleGeneration != generation) {
                terminateProcess(process);
                return;
            }

            serveProcess = process;
        }

        appendLog("[app] Ollama process started");

        Thread outputThread = new Thread(
                () -> pumpServerOutput(generation, process),
                "ollama-output");

        outputThread.setDaemon(true);
        outputThread.start();

        Thread monitorThread = new Thread(
                () -> monitorServerProcess(generation, process),
                "ollama-monitor");

        monitorThread.setDaemon(true);
        monitorThread.start();

        awaitReady(generation, process);
    }

    private void pumpServerOutput(long generation, Process process) {
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(
                        process.getInputStream(),
                        StandardCharsets.UTF_8))) {

            String line;

            while ((line = reader.readLine()) != null) {
                appendLog("[ollama] " + line);
            }

        } catch (IOException e) {
            if (isCurrentGeneration(generation)) {
                appendLog(
                        "[app] output reader: " + describeThrowable(e));
            }
        }
    }

    private void monitorServerProcess(
            long generation,
            Process process) {

        final int exitCode;

        try {
            exitCode = process.waitFor();

        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;

        } catch (Throwable t) {
            appendLog(
                    "[app] process monitor error: " + describeThrowable(t));
            return;
        }

        appendLog("[app] Ollama process exited with code " + exitCode);

        synchronized (this) {
            if (lifecycleGeneration != generation
                    || serveProcess != process) {
                return;
            }

            serveProcess = null;

            if (state != State.STOPPED) {
                setState(
                        State.FAILED,
                        "Ollama process exited with code " + exitCode);
            }
        }
    }

    private void awaitReady(long generation, Process process) {
        final long deadline =
                System.currentTimeMillis() + STARTUP_TIMEOUT_MS;

        while (System.currentTimeMillis() < deadline) {
            synchronized (this) {
                if (lifecycleGeneration != generation
                        || serveProcess != process) {
                    return;
                }

                if (!process.isAlive()) {
                    return;
                }
            }

            if (isServerUp(PORT)) {
                synchronized (this) {
                    if (lifecycleGeneration != generation
                            || serveProcess != process
                            || !process.isAlive()) {
                        return;
                    }

                    setState(
                            State.RUNNING,
                            "Ollama is listening on " + address());
                }

                return;
            }

            try {
                Thread.sleep(READY_POLL_MS);

            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }

        synchronized (this) {
            if (lifecycleGeneration != generation
                    || serveProcess != process
                    || !process.isAlive()) {
                return;
            }

            serveProcess = null;

            setState(
                    State.FAILED,
                    "Ollama did not become ready within "
                            + (STARTUP_TIMEOUT_MS / 1000) + " seconds");
        }

        appendLog("[app] terminating process after startup timeout");
        terminateProcess(process);
    }

    private void terminateProcess(Process process) {
        if (process == null) {
            return;
        }

        try {
            if (process.isAlive()) {
                process.destroy();

                if (!process.waitFor(3, TimeUnit.SECONDS)) {
                    appendLog(
                            "[app] graceful stop timed out; forcing termination");

                    process.destroyForcibly();
                    process.waitFor(2, TimeUnit.SECONDS);
                }
            }

        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();

            try {
                process.destroyForcibly();
            } catch (Throwable ignored) {
                // Process may already have exited.
            }

        } catch (Throwable t) {
            appendLog(
                    "[app] process termination error: "
                            + describeThrowable(t));

            try {
                process.destroyForcibly();
            } catch (Throwable ignored) {
                // Process may already have exited.
            }
        }
    }

    public void stop() {
        final Process process;
        final long stopGeneration;

        synchronized (this) {
            if (stopInProgress) {
                return;
            }

            stopGeneration = ++lifecycleGeneration;
            startScheduled = false;

            process = serveProcess;
            serveProcess = null;

            if (process == null) {
                setState(State.STOPPED, "not running");
                return;
            }

            stopInProgress = true;
            setState(State.STOPPED, "stopping Ollama");
        }

        Thread shutdown = new Thread(() -> {
            try {
                terminateProcess(process);

            } finally {
                synchronized (OllamaManager.this) {
                    if (lifecycleGeneration == stopGeneration) {
                        setState(State.STOPPED, "not running");
                        stopInProgress = false;
                    }
                }
            }
        }, "ollama-stop");

        shutdown.setDaemon(true);
        shutdown.start();
    }

    public static String address() {
        return HOST + ":" + PORT;
    }

    public static boolean isServerUp(int port) {
        Socket socket = new Socket();

        try {
            socket.connect(
                    new InetSocketAddress(HOST, port),
                    400);
            return true;

        } catch (IOException e) {
            return false;

        } finally {
            closeQuietly(socket);
        }
    }

    // ---------------------------------------------------------------
    // Command execution
    // ---------------------------------------------------------------

    public int runShell(String commandLine, OutputSink sink) {
        return runProcess(
                new String[]{
                        "/system/bin/sh",
                        "-c",
                        commandLine
                },
                sink);
    }

    public int runProcess(String[] command, OutputSink sink) {
        Process process = null;

        try {
            process = newProcess(command);

            if (sink != null) {
                sink.onProcess(process);
            }

            pumpInto(process, sink);

            return process.waitFor();

        } catch (IOException e) {
            if (sink != null) {
                sink.onLine("error: " + describeThrowable(e));
            }
            return -1;

        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return -1;

        } catch (Throwable t) {
            if (sink != null) {
                sink.onLine("error: " + describeThrowable(t));
            }
            return -1;

        } finally {
            if (process != null) {
                process.destroy();
            }
        }
    }

    private Process newProcess(String[] command) throws IOException {
        return newProcess(command, null, null);
    }

    private Process newProcess(
            String[] command,
            String extraEnvironmentKey,
            String extraEnvironmentValue) throws IOException {

        ProcessBuilder builder = new ProcessBuilder(command);

        File home = NativePayload.homeDir(app);
        NativePayload.mkdirs(home);

        builder.directory(home);
        builder.redirectErrorStream(true);

        Map<String, String> env = builder.environment();
        env.clear();
        env.putAll(NativePayload.environment(app));

        if (extraEnvironmentKey != null
                && extraEnvironmentValue != null) {
            env.put(extraEnvironmentKey, extraEnvironmentValue);
        }

        return builder.start();
    }

    private void pumpInto(Process process, OutputSink sink)
            throws IOException {

        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(
                        process.getInputStream(),
                        StandardCharsets.UTF_8))) {

            String line;

            while ((line = reader.readLine()) != null) {
                if (sink != null) {
                    sink.onLine(line);
                }

                if (sink != null && sink.isCancelled()) {
                    process.destroy();
                    return;
                }
            }
        }
    }

    public int runCli(List<String> args, OutputSink sink) {
        List<String> command = new ArrayList<>();

        command.add(
                NativePayload.ollamaBinary(app).getAbsolutePath());

        command.addAll(args);

        return runProcess(
                command.toArray(new String[0]),
                sink);
    }

    public static boolean writeLine(Process process, String text) {
        if (process == null) {
            return false;
        }

        OutputStream out = process.getOutputStream();

        if (out == null) {
            return false;
        }

        try {
            out.write(
                    (text + "\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
            return true;

        } catch (IOException e) {
            return false;
        }
    }

    // ---------------------------------------------------------------
    // State and logging
    // ---------------------------------------------------------------

    private void setState(State newState, String newDetail) {
        state = newState;
        detail = newDetail;

        appendLog("[app] " + newDetail);

        main.post(() -> {
            for (Listener listener : listeners) {
                listener.onStateChanged(newState, newDetail);
            }
        });
    }

    private void appendLog(String line) {
        if (line == null) {
            return;
        }

        synchronized (logBuffer) {
            logBuffer.addLast(line);

            while (logBuffer.size() > MAX_LOG_LINES) {
                logBuffer.removeFirst();
            }
        }

        main.post(() -> {
            for (Listener listener : listeners) {
                listener.onLogLine(line);
            }
        });
    }

    static String describeThrowable(Throwable t) {
        if (t == null) {
            return "unknown error";
        }

        String message = t.getMessage();

        return t.getClass().getSimpleName()
                + (message == null ? "" : ": " + message);
    }

    private static void closeQuietly(Closeable closeable) {
        if (closeable == null) {
            return;
        }

        try {
            closeable.close();
        } catch (IOException ignored) {
            // Nothing useful to do with a failed close.
        }
    }
}
