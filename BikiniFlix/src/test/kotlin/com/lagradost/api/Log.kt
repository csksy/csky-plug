package com.lagradost.api

/**
 * No-op stand-in for CloudStream's Log so plugin classes that only use it for
 * logging can run on the JVM in unit tests. The real class is provided by the
 * CloudStream app at runtime.
 */
object Log {
    fun d(tag: String, msg: String) {}
    fun e(tag: String, msg: String) {}
    fun i(tag: String, msg: String) {}
    fun w(tag: String, msg: String) {}
}
