package dev.shinsou.kmp.content.blob

/**
 * The other process of [ImportScratchTwoProcessTest]: opens a session over the directory in args[0], writes a scratch file, prints its path, and holds the session
 * until its stdin closes (then closes it) or it is killed.
 */
fun main(args: Array<String>) {
    if (args.getOrNull(1) == "sweep") {
        // The sweeping mode: sweeps the directory once and prints how many entries it removed.
        println(ImportScratchDirectory(args[0]).sweepStale())
        return
    }
    val scratch = ImportScratchDirectory(args[0])
    val session = scratch.openSession()
    val file = session.newFile()
    session.fileSystem.write(file) { writeUtf8("owner") }
    println(file.toString())
    System.out.flush()
    while (System.`in`.read() >= 0) {
        // Wait for the parent to close the pipe.
    }
    session.close()
}
