package com.example.impact

import kotlin.system.exitProcess

fun main(args: Array<String>) {
    val exitCode = ImpactCliRunner().run(args.toList())
    if (exitCode != ImpactCliRunner.EXIT_SUCCESS) {
        exitProcess(exitCode)
    }
}
