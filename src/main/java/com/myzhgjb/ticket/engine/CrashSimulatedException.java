package com.myzhgjb.ticket.engine;

/** 模拟进程被强杀：用于演示"崩溃窗口"与恢复。 */
public class CrashSimulatedException extends RuntimeException {
    public CrashSimulatedException(String message) {
        super(message);
    }
}
