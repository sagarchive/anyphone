// android/src/app/anyphone/Engine.java
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
package app.anyphone;

import java.io.File;
import java.io.IOException;
import java.util.List;

/**
 * The shared engine as a child process. Free of Android classes, so the same code is tested against
 * the real engine on a desktop.
 */
public final class Engine extends Pipe {
    public Engine(List<String> command, Listener listener) throws IOException {
        this(new ProcessBuilder(command).redirectError(new File("/dev/null")).start(), listener);
    }

    private Engine(Process p, Listener listener) {
        super("engine", p.getInputStream(), p.getOutputStream(), listener, p::destroy);
    }
}
