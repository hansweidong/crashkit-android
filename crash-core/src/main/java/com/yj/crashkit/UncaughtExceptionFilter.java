package com.yj.crashkit;

/**
 * 宿主对未捕获异常的过滤。
 *
 * 返回 {@code true} 表示这条异常由宿主消化，CrashKit 不落盘、不交给系统
 * {@code KillApplicationHandler}。用于自定义 {@link Throwable}（登录态、可恢复网络错误等）。
 */
public interface UncaughtExceptionFilter {
    boolean shouldIgnore(Thread thread, Throwable error);
}
