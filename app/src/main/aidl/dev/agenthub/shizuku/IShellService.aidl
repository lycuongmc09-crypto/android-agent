package dev.agenthub.shizuku;

import dev.agenthub.shizuku.ExecResult;

// Shizuku UserService: runs in the Shizuku process as shell (uid 2000)
// or root (uid 0). destroy() MUST use transaction code 16777114 (Shizuku
// lifecycle protocol); do not renumber. Custom methods start at 1.
interface IShellService {
    ExecResult exec(String command, long timeoutMillis) = 1;
    String ping() = 2;
    void destroy() = 16777114;
}
