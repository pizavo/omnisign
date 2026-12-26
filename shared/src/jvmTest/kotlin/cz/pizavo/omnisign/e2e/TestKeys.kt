package cz.pizavo.omnisign.e2e

import java.security.KeyPair
import java.security.KeyPairGenerator

/**
 * The size of a key in bits, unless a spec asks for another. DSS's policy accepts it until 2035, as it does 4096 bits,
 * and it is made in a quarter of the time.
 */
internal const val TEST_KEY_SIZE = 3072

/** The key pairs made in this process, by their size in bits. */
private val keyPairs = mutableMapOf<Int, MutableList<KeyPair>>()

/** How many of the [keyPairs] of a size the running spec has been given. */
private val given = mutableMapOf<Int, Int>()

/**
 * An RSA key pair of [size] bits that the running spec has not been given yet.
 *
 * Making one takes longer than most of what a spec does with it, so a key pair stays in memory and is given to the
 * specs that run later in the same process too, once to each. No spec reads what another one signed.
 */
internal fun testKeyPair(size: Int = TEST_KEY_SIZE): KeyPair = synchronized(keyPairs) {
	val made = keyPairs.getOrPut(size, ::mutableListOf)
	val index = given[size] ?: 0
	if (index == made.size) made += KeyPairGenerator.getInstance("RSA").apply { initialize(size) }.generateKeyPair()
	given[size] = index + 1
	made[index]
}

/** Lets the next spec be given every key pair that the specs before it were given. */
internal fun reuseTestKeyPairs() = synchronized(keyPairs) { given.clear() }
