package dev.andre.homecontrol.testsupport;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Finds the test code that fails because something took too long: a limit on a time measured with the machine's clock,
 * a wait that gives up within a second, and JUnit's {@code assertTimeout}, which measures a time and does not end what
 * hangs. Such a test fails on a busy machine with nothing broken. It reads the source, one statement at a time, so it
 * finds what is written the usual way, not every way: a time that a helper method measures or a fake records passes.
 */
public final class ElapsedTimeLimits {

    private static final Pattern MEASURED_SINCE =
            Pattern.compile("(?:nanoTime|currentTimeMillis)\\(\\) - |, Instant\\.now\\(\\)\\)");
    private static final Pattern LEFT_UNTIL =
            Pattern.compile(" - System\\.(?:nanoTime|currentTimeMillis)\\(\\)|\\(Instant\\.now\\(\\), ");
    private static final Pattern AT_MOST = Pattern.compile("\\.is(?:Less|Between|StrictlyBetween|CloseTo|Negative)");
    private static final Pattern AT_LEAST =
            Pattern.compile("\\.is(?:Greater|Between|StrictlyBetween|CloseTo|Positive|NotNegative)");
    private static final Pattern ASSIGNED = Pattern.compile("\\b(\\w++) = ");
    private static final Pattern ASSERTED = Pattern.compile("assertThat\\((\\w+)[).]");
    private static final String ASSERT_TIMEOUT = "assertTimeout(";
    private static final String SHORT_WAIT = "atMost(Duration.ofMillis(";

    private ElapsedTimeLimits() {
    }

    /** Where the Java files below a folder limit an elapsed time, each as {@code path:line}. */
    public static List<String> in(Path sources) throws IOException {
        List<String> found = new ArrayList<>();
        try (Stream<Path> files = Files.walk(sources)) {
            for (Path file : files.filter(path -> path.toString().endsWith(".java")).sorted().toList()) {
                for (int line : linesOf(Files.readString(file))) {
                    found.add(sources.relativize(file) + ":" + line);
                }
            }
        }
        return found;
    }

    /** The lines of a Java file on which a statement that limits an elapsed time ends. */
    static List<Integer> linesOf(String source) {
        List<Integer> lines = new ArrayList<>();
        Set<String> since = new HashSet<>();
        Set<String> until = new HashSet<>();
        int line = 1;
        for (String statement : source.split(";")) {
            line += (int) statement.chars().filter(character -> character == '\n').count();
            boolean measured = measures(statement, MEASURED_SINCE, since);
            boolean left = measures(statement, LEFT_UNTIL, until);
            if (measured && AT_MOST.matcher(statement).find() || left && AT_LEAST.matcher(statement).find()
                    || statement.contains(ASSERT_TIMEOUT) || statement.contains(SHORT_WAIT)) {
                lines.add(line);
            }
        }
        return lines;
    }

    /** Whether the statement measures such a time or asserts on one that an earlier statement measured. */
    private static boolean measures(String statement, Pattern time, Set<String> names) {
        if (time.matcher(statement).find()) {
            Matcher assigned = ASSIGNED.matcher(statement);
            if (assigned.find()) {
                names.add(assigned.group(1));
            }
            return true;
        }
        return ASSERTED.matcher(statement).results().anyMatch(asserted -> names.contains(asserted.group(1)));
    }
}
