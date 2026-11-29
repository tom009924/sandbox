package com.example.deadcode.asm

import kotlin.system.exitProcess

fun main(args: Array<String>) {
    val exitCode = DeadCodeCliRunner().run(args.toList())
    if (exitCode != DeadCodeCliRunner.EXIT_SUCCESS) {
        exitProcess(exitCode)
    }
}
