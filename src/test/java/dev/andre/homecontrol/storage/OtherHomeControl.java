package dev.andre.homecontrol.storage;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Another process that uses a data directory as Home Control does: it locks it, and holds it until it is closed. */
final class OtherHomeControl implements AutoCloseable {

    private static final String ANSWER = "answer: ";
    static final String LOCKED = "locked";

    private final Process process;
    private final String answer;

    private OtherHomeControl(Process process, String answer) {
        this.process = process;
        this.answer = answer;
    }

    /** Starts the process and waits until it has tried to lock {@code directory}. */
    static OtherHomeControl on(Path directory) throws IOException {
        return start(directory, List.of());
    }

    /**
     * As {@link #on}, for a process that can create files but write nothing into them, as on a full disk: the system
     * refuses it every byte past a file size of 0. The JVM's own performance file would be one of these.
     */
    static OtherHomeControl withoutRoomOn(Path directory) throws IOException {
        return start(directory, List.of("sh", "-c", "ulimit -f 0 && exec \"$@\"", "sh"), "-XX:-UsePerfData");
    }

    private static OtherHomeControl start(Path directory, List<String> launcher, String... options) throws IOException {
        String java = ProcessHandle.current().info().command().orElseThrow();
        String classpath = System.getProperty("home-control.test.runtime-classpath");
        assertThat(classpath).as("home-control.test.runtime-classpath is set by build.gradle.kts").isNotBlank();
        List<String> command = new ArrayList<>(launcher);
        command.add(java);
        command.addAll(List.of(options));
        command.addAll(List.of("-cp", classpath, OtherHomeControl.class.getName(), directory.toString()));
        Process process = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        BufferedReader output = process.inputReader();
        String line = output.readLine();
        while (line != null && !line.startsWith(ANSWER)) {
            line = output.readLine();
        }
        return new OtherHomeControl(process, line == null ? "nothing" : line.substring(ANSWER.length()));
    }

    /** {@link #LOCKED}, or why it could not lock the directory. */
    String answer() {
        return answer;
    }

    long pid() {
        return process.pid();
    }

    /** Kills it, as a crash or a power cut would: it cleans nothing up. */
    @Override
    public void close() {
        process.destroyForcibly().onExit().join();
    }

    static void main(String[] arguments) throws IOException {
        String answer = LOCKED;
        try {
            new DataDirectory(Path.of(arguments[0])).lock();
        } catch (DataDirectoryInUseException e) {
            answer = e.getMessage();
        }
        IO.println(ANSWER + answer);
        System.in.transferTo(System.out); // until it is killed
    }
}
