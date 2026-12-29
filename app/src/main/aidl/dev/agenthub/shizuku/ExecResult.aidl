package dev.agenthub.shizuku;

parcelable ExecResult {
    String stdout;
    String stderr;
    int exitCode;
    boolean timedOut;
    String via;
}
