package com.mydeepdesign.phub

import java.io.File
import kotlin.random.Random

/** Android app_process harness. Use an isolated working directory containing the asset and base.tsv. */
object LexiconReplay {
    @JvmStatic fun main(args: Array<String>) {
        val lex = CompanionLexicon(File("companion.lex").reader())
        val mode = args.single()
        val answers = if (mode == "input") emptyMap() else File("$mode.raw").readLines()
            .map { it.split('\t') }.associate { it[2] to it.last() }
        for (line in File("base.tsv").readLines()) {
            val (key, system, event) = line.split('\t')
            val plan = lex.plan(event, "活泼体贴的游戏队友", emptyList(), Random(key.hashCode() xor 2026))
            if (mode == "input") {
                if (plan?.immediate == null) {
                    val extra = plan?.let { "\u0001" + it.hint }.orEmpty()
                    println("$key\t$system$extra\t$event")
                }
            } else {
                val raw = answers[key]
                val reply = plan?.immediate ?: if (plan == null) requireNotNull(raw)
                    else lex.finish(plan, requireNotNull(raw), emptyList())
                val path = when {
                    plan == null -> "unmatched"
                    plan.immediate != null -> "direct"
                    reply != raw?.trim() -> "fallback"
                    else -> "model"
                }
                println("$key\t$path\t${plan?.scene.orEmpty()}\t$reply")
            }
        }
    }
}
