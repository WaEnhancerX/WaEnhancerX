package com.waenhancer.calls;

import java.io.File;
import java.io.IOException;

/** Turns a streamable ADTS recording into a seekable MPEG-4 file. Replaceable in tests. */
public interface AudioRemuxer {
    /** Returns true when {@code output} now holds the complete audio of {@code adts}. */
    boolean remuxAdtsToM4a(File adts, File output) throws IOException;
}
