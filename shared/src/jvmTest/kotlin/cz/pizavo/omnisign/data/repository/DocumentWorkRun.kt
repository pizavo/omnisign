package cz.pizavo.omnisign.data.repository

import kotlinx.coroutines.runBlocking

/** [DocumentWork.during] for a [block] that never suspends, all of it on the thread that calls this. */
internal fun <T> DocumentWork.run(block: () -> T): T = runBlocking { during { block() } }
