#!/usr/bin/env python3
"""Run the production long-extra parser block with a plain JDK."""
from pathlib import Path
import subprocess
import tempfile
import textwrap

source = (Path(__file__).resolve().parents[1] / 'app/src/main/java/com/termux/api/SocketListener.java').read_text()
pattern = next(line.strip() for line in source.splitlines() if 'Pattern EXTRA_LONG =' in line)
start = source.index('m = EXTRA_LONG.matcher(cmdline);')
end = source.index('cmdline = m.replaceAll("");', start) + len('cmdline = m.replaceAll("");')
block = source[start:end]
java = '''import java.util.*;
import java.util.regex.*;
import java.io.*;
public class LongExtraTest {
    static final String LOG_TAG = "test";
    static class Logger { static void logInfo(String tag, String msg) {} }
    ''' + pattern + '''
    static void check(String cmdline, Long expected, boolean invalid) throws Exception {
        HashMap<String, Long> longExtras = new HashMap<>();
        boolean err = false;
        Matcher m;
        StringWriter out = new StringWriter();
        ''' + block + '''
        if (err != invalid || !Objects.equals(longExtras.get("key"), expected))
            throw new AssertionError("unexpected parse result");
        if (expected != null && !cmdline.trim().isEmpty()) throw new AssertionError(cmdline);
        if (expected == null && !invalid && cmdline.trim().isEmpty()) throw new AssertionError("malformed input consumed");
    }
    public static void main(String[] args) throws Exception {
        for (long value : new long[]{0, -1, 111007625, 2147483648L, -2147483649L, Long.MIN_VALUE, Long.MAX_VALUE})
            check("--el key " + value, value, false);
        check("--el key 9223372036854775808", null, true);
        check("--el key -9223372036854775809", null, true);
        check("--el key 123abc", null, false);
        check("--el key 1.5", null, false);
        check("--ela key 1,2", null, false);
        System.out.println("12 parser cases passed");
    }
}
'''
with tempfile.TemporaryDirectory() as tmp:
    path = Path(tmp) / 'LongExtraTest.java'
    path.write_text(java)
    subprocess.run(['java', str(path)], check=True)
