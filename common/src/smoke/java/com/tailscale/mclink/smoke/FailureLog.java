package com.tailscale.mclink.smoke;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads the game log as it is written and keeps the failures the mod reports there, so that
 * the smoke test can check that each one is logged with its cause, and logged once. It also
 * counts the notes about helper output the mod could not read, which tell the test how far
 * the mod has read.
 */
final class FailureLog extends AbstractAppender {
    private static final Pattern FAILURE = Pattern.compile("Meerkat failed \\((\\w+)\\)");

    private final List<String> codes = new CopyOnWriteArrayList<>();
    private final AtomicInteger skippedLines = new AtomicInteger();

    FailureLog() {
        super("mclink-smoke-failures", null, null, true, Property.EMPTY_ARRAY);
        start();
        ((Logger) LogManager.getRootLogger()).addAppender(this);
    }

    @Override
    public void append(LogEvent event) {
        if (event.getLoggerName().equals("mclink/helper") && event.getLevel() == Level.WARN
                && event.getMessage().getFormattedMessage().startsWith("Skipping helper output")) {
            skippedLines.incrementAndGet();
        }
        if (!event.getLoggerName().equals("mclink")) return;
        Matcher failure = FAILURE.matcher(event.getMessage().getFormattedMessage());
        if (failure.matches()) {
            codes.add(event.getThrown() == null ? failure.group(1) + " without its cause" : failure.group(1));
        }
    }

    /** How many notes about a line of helper output that was skipped have been logged so far. */
    int skippedLines() {
        return skippedLines.get();
    }

    /** How many failures have been logged so far. */
    int count() {
        return codes.size();
    }

    /** The codes of the failures logged after the first {@code count}, in order. */
    List<String> since(int count) {
        return List.copyOf(codes.subList(count, codes.size()));
    }
}
