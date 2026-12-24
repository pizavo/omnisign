package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.data.serializer.JsonConfigSerializer
import cz.pizavo.omnisign.data.serializer.XmlConfigSerializer
import cz.pizavo.omnisign.data.serializer.YamlConfigSerializer
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.CustomTrustedListConfig
import cz.pizavo.omnisign.domain.model.config.ProfileConfig
import cz.pizavo.omnisign.domain.model.config.RenewalJob
import cz.pizavo.omnisign.domain.model.config.TrustServiceDraft
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateRef
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.config.enums.ConfigFormat
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.port.ConfigSerializerRegistry
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.usecase.ExportImportConfigUseCase
import cz.pizavo.omnisign.domain.usecase.ManageProfileUseCase
import cz.pizavo.omnisign.domain.usecase.SetGlobalConfigUseCase
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.mockk
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import java.nio.file.Path
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * Verifies that a save of [FileConfigRepository] keeps every setting of the file that this version does not know,
 * as a newer one wrote it, wherever it stands, as long as the block it belongs to is still there; that what the user
 * removed goes with everything in it, as does what belonged to the timestamp server, proxy or trusted list at an
 * address that was replaced; that an object in a list is told from the others by its settings and its name; and
 * that an export holds none of these settings, whose values nobody has looked at.
 *
 * The files stand for those of a newer version: every setting this version does not know is called `new...`. Each
 * test compares the whole file a save leaves with the one there was, so nothing else may change either.
 */
class UnknownSettingsTest : FunSpec({

	val dir = tempdir()

	/** A configuration file called [name] that holds [text], and a repository over it. */
	fun stored(name: String, text: String): Pair<Path, ConfigRepository> {
		val path = Path.of(dir.absolutePath, name)
		path.writeText(text)
		return path to FileConfigRepository(path)
	}

	/** The JSON [text] holds, to compare two files whatever the order and the layout of their settings. */
	fun json(text: String): JsonElement = Json.parseToJsonElement(text)

	/** Read the configuration, make [change] and save it, as every change to the configuration does. */
	suspend fun ConfigRepository.change(change: AppConfig.() -> AppConfig) =
		saveConfig(loadConfig().shouldBeRight().change()).shouldBeRight()

	val everywhere = """{
		"newTop": {"newInner": [1, 2.5, "3", true, null, {"newDeep": -4}]},
		"newNull": null,
		"global": {
			"newGlobal": "a",
			"defaultSignatureLevel": "PADES_BASELINE_T",
			"timestampServer": {"url": "https://tsa.example.com", "newTsa": 1},
			"ocsp": {"timeout": 5000, "newOcsp": 2},
			"crl": {"newCrl": 3},
			"validation": {
				"newValidation": 4,
				"algorithmConstraints": {"newConstraint": 5},
				"customTrustedLists": [{"name": "tl", "source": "https://example.com/tl.xml", "newList": 6}],
				"trustedCertificates": [{"type": "CA", "path": "/ca.pem", "newCertificate": 7}]
			},
			"customPkcs11Libraries": [{"name": "token", "path": "/usr/lib/token.so", "newLibrary": 8}],
			"proxy": {"host": "proxy.example.com", "port": 3128, "newProxy": 9}
		},
		"profiles": {
			"work": {
				"name": "work",
				"newProfile": 10,
				"timestampServer": {"url": "https://tsa.example.org", "newProfileTsa": 11},
				"ocsp": {"newProfileOcsp": 12},
				"validation": {"newProfileValidation": 13}
			},
			"home": {"name": "home", "newProfile": {"newInner": 14}}
		},
		"tlDrafts": {
			"draft": {
				"name": "draft",
				"newDraft": 15,
				"schemeOperatorAddress": {
					"streetAddress": "Technicka 2",
					"locality": "Praha",
					"countryName": "CZ",
					"electronicAddress": "mailto:tl@example.com",
					"newAddress": 16
				},
				"trustServiceProviders": [
					{
						"name": "provider",
						"newProvider": 17,
						"services": [
							{
								"name": "service",
								"typeIdentifier": "https://type.example.com",
								"status": "https://status.example.com",
								"certificatePath": "/service.pem",
								"newService": 18
							}
						]
					}
				]
			}
		},
		"renewalJobs": {"nightly": {"name": "nightly", "globs": ["/archive/*.pdf"], "newJob": 19}},
		"schedulerConfig": {"newScheduler": 20}
	}"""

	test("a save keeps every unknown setting where it stands, and changes only what was changed") {
		val (path, repository) = stored("everywhere.json", everywhere)

		SetGlobalConfigUseCase(repository)() { copy(defaultHashAlgorithm = HashAlgorithm.SHA512) }.shouldBeRight()

		val changed = everywhere.replace("\"newGlobal\"", "\"defaultHashAlgorithm\": \"SHA512\", \"newGlobal\"")
		json(path.readText()) shouldBe json(changed)
	}

	test("choosing the active profile keeps every unknown setting as well") {
		val (path, repository) = stored("active.json", everywhere)

		repository.setActiveProfile("work").shouldBeRight()

		json(path.readText()) shouldBe json(everywhere.replaceFirst("{", "{\"activeProfile\": \"work\","))
	}

	test("a second save keeps them too, and a file without any is written as before") {
		val (path, repository) = stored("twice.json", everywhere)
		repository.change { this }
		repository.change { this }
		json(path.readText()) shouldBe json(everywhere)

		val (plain, other) = stored("plain.json", """{"global": {"crl": {"timeout": 30000}}}""")
		other.saveConfig(AppConfig(activeProfile = "work", profiles = mapOf("work" to ProfileConfig("work"))))
			.shouldBeRight()
		plain.readText() shouldBe """
			{
			    "profiles": {
			        "work": {
			            "name": "work"
			        }
			    },
			    "activeProfile": "work"
			}
		""".trimIndent()
	}

	test("what the user removed goes with everything in it, and all the rest stays") {
		val (path, repository) = stored(
			"removed.json",
			"""{
				"newTop": 1,
				"global": {
					"newGlobal": 2,
					"timestampServer": {"url": "https://tsa.example.com", "newTsa": "removed"},
					"proxy": {"host": "proxy.example.com", "port": 3128, "newProxy": "removed"},
					"validation": {
						"customTrustedLists": [
							{"name": "first", "source": "https://example.com/1.xml", "newList": "removed"},
							{"name": "second", "source": "https://example.com/2.xml", "newList": 3}
						]
					},
					"customPkcs11Libraries": [{"name": "token", "path": "/token.so", "newLibrary": "removed"}]
				},
				"profiles": {
					"work": {"name": "work", "newProfile": "removed", "ocsp": {"newOcsp": "removed"}},
					"home": {"name": "home", "newProfile": 4, "crl": {"timeout": 10, "newCrl": "removed"}}
				},
				"renewalJobs": {
					"nightly": {"name": "nightly", "globs": ["/a.pdf"], "newJob": "removed"},
					"weekly": {"name": "weekly", "globs": ["/b.pdf"], "newJob": 5}
				}
			}""",
		)

		repository.change {
			copy(
				global = global.copy(
					timestampServer = null,
					proxy = null,
					validation = global.validation.copy(
						customTrustedLists = global.validation.customTrustedLists.filter { it.name == "second" },
					),
					customPkcs11Libraries = emptyList(),
				),
				profiles = mapOf("home" to profiles.getValue("home").copy(crl = null)),
				renewalJobs = renewalJobs - "nightly",
			)
		}

		json(path.readText()) shouldBe json(
			"""{
				"newTop": 1,
				"global": {
					"newGlobal": 2,
					"validation": {
						"customTrustedLists": [{"name": "second", "source": "https://example.com/2.xml", "newList": 3}]
					}
				},
				"profiles": {"home": {"name": "home", "newProfile": 4}},
				"renewalJobs": {"weekly": {"name": "weekly", "globs": ["/b.pdf"], "newJob": 5}}
			}""",
		)
	}

	test("an object of a list keeps its settings when it is changed or moved, and a new one takes none from another") {
		val (path, repository) = stored(
			"lists.json",
			"""{"global": {"validation": {"customTrustedLists": [
				{"name": "first", "source": "https://example.com/1.xml", "newList": 1},
				{"name": "second", "source": "https://example.com/2.xml", "newList": 2},
				{"name": "twice", "source": "https://example.com/3.xml", "newList": 3},
				{"name": "twice", "source": "https://example.com/4.xml", "newList": 4}
			]}}}""",
		)

		repository.change {
			val (first, second, twice, again) = global.validation.customTrustedLists
			val lists = listOf(
				CustomTrustedListConfig("new", "https://example.com/1.xml"),
				second.copy(signingCertPath = "/2.pem"),
				first,
				twice,
				again,
				again.copy(source = "https://example.com/5.xml"),
			)
			copy(global = global.copy(validation = global.validation.copy(customTrustedLists = lists)))
		}

		json(path.readText()) shouldBe json(
			"""{"global": {"validation": {"customTrustedLists": [
				{"name": "new", "source": "https://example.com/1.xml"},
				{"name": "second", "source": "https://example.com/2.xml", "signingCertPath": "/2.pem", "newList": 2},
				{"name": "first", "source": "https://example.com/1.xml", "newList": 1},
				{"name": "twice", "source": "https://example.com/3.xml", "newList": 3},
				{"name": "twice", "source": "https://example.com/4.xml", "newList": 4},
				{"name": "twice", "source": "https://example.com/5.xml"}
			]}}}""",
		)
	}

	val addresses = """{
		"global": {
			"newGlobal": 1,
			"timestampServer": {"url": "https://a.example/tsr", "timeout": 5000, "newAccount": "a"},
			"proxy": {"host": "proxy.example", "port": 3128, "newDomain": "p"},
			"validation": {"customTrustedLists": [
				{"name": "tl", "source": "https://a.example/tl.xml", "newPin": "l"},
				{"name": "file", "source": "/lists/file.xml", "newPin": "f"}
			]}
		},
		"profiles": {
			"work": {
				"name": "work",
				"newProfile": 2,
				"timestampServer": {"url": "https://b.example/tsr", "newAccount": "b"}
			}
		}
	}"""

	test("the unknown settings of a timestamp server, a proxy or a trusted list go when its address is replaced") {
		for ((host, port) in listOf("proxy.example" to 8080, "other.example" to 3128)) {
			val (path, repository) = stored("replaced-$port.json", addresses)

			repository.change {
				val (list, file) = global.validation.customTrustedLists
				val lists = listOf(list.copy(source = "https://a.example/2.xml"), file.copy(source = "/lists/FILE.xml"))
				val work = profiles.getValue("work")
				copy(
					global = global.copy(
						timestampServer = global.timestampServer?.copy(url = "https://other.example/tsr"),
						proxy = global.proxy?.copy(host = host, port = port),
						validation = global.validation.copy(customTrustedLists = lists),
					),
					profiles = mapOf(
						"work" to work.copy(timestampServer = work.timestampServer?.copy(url = "http://b.example/tsr")),
					),
				)
			}

			json(path.readText()) shouldBe json(
				"""{
					"global": {
						"newGlobal": 1,
						"timestampServer": {"url": "https://other.example/tsr", "timeout": 5000},
						"proxy": {"host": "$host", "port": $port},
						"validation": {"customTrustedLists": [
							{"name": "tl", "source": "https://a.example/2.xml"},
							{"name": "file", "source": "/lists/FILE.xml"}
						]}
					},
					"profiles": {
						"work": {"name": "work", "newProfile": 2, "timestampServer": {"url": "http://b.example/tsr"}}
					}
				}""",
			)
		}
	}

	test("they stay when the address is only written otherwise, or another setting beside it changes") {
		val (path, repository) = stored("same-address.json", addresses)

		repository.change {
			val (list, file) = global.validation.customTrustedLists
			val lists = listOf(list.copy(signingCertPath = "/tl.pem"), file)
			copy(
				global = global.copy(
					timestampServer = global.timestampServer?.copy(url = "https://A.example:443/other"),
					proxy = global.proxy?.copy(host = "Proxy.example", username = "alice"),
					validation = global.validation.copy(customTrustedLists = lists),
				),
			)
		}

		json(path.readText()) shouldBe json(
			addresses
				.replace("https://a.example/tsr", "https://A.example:443/other")
				.replace("\"host\": \"proxy.example\"", "\"host\": \"Proxy.example\", \"username\": \"alice\"")
				.replace("a.example/tl.xml\"", "a.example/tl.xml\", \"signingCertPath\": \"/tl.pem\""),
		)
	}

	test("a URL or a host that names no server or proxy keeps its unknown settings while it is not changed") {
		val text = """{"global": {
			"timestampServer": {"url": "tsa.example", "newAccount": 1},
			"proxy": {"host": "http://proxy.example", "port": 3128, "newDomain": 2}
		}}"""
		val (path, repository) = stored("no-address.json", text)

		SetGlobalConfigUseCase(repository)() { copy(defaultHashAlgorithm = HashAlgorithm.SHA512) }.shouldBeRight()

		val changed = text.replace("\"timestampServer\"", "\"defaultHashAlgorithm\": \"SHA512\", \"timestampServer\"")
		json(path.readText()) shouldBe json(changed)
	}

	/** A draft of a trusted list whose provider has [services], each as the settings beside its name and type. */
	fun draftWith(vararg services: String): String {
		val written = services.joinToString {
			"""{"name": "tsa", "typeIdentifier": "https://type.example", "status": "https://status.example", $it}"""
		}
		return """{"tlDrafts": {"draft": {
			"name": "draft",
			"trustServiceProviders": [{"name": "provider", "services": [$written]}]
		}}}"""
	}

	/** Make [change] to the services of the only provider of the draft [draftWith] writes. */
	suspend fun ConfigRepository.changeServices(change: List<TrustServiceDraft>.() -> List<TrustServiceDraft>) = change {
		val draft = tlDrafts.getValue("draft")
		val provider = draft.trustServiceProviders.single().run { copy(services = services.change()) }
		copy(tlDrafts = mapOf("draft" to draft.copy(trustServiceProviders = listOf(provider))))
	}

	test("of two services of one name, each keeps its own unknown settings when the other is removed or changed") {
		val first = """"certificatePath": "/1.pem", "newService": 1"""
		val second = """"certificatePath": "/2.pem", "newService": 2"""

		val (removed, repository) = stored("service-removed.json", draftWith(first, second))
		repository.changeServices { drop(1) }
		json(removed.readText()) shouldBe json(draftWith(second))

		val (swapped, other) = stored("service-swapped.json", draftWith(first, second))
		other.changeServices { listOf(last(), first().copy(certificatePath = "/3.pem")) }
		json(swapped.readText()) shouldBe
			json(draftWith(second, """"certificatePath": "/3.pem", "newService": 1"""))
	}

	test("of two trusted lists of one name, a changed one keeps the unknown settings of the list at its address") {
		val (path, repository) = stored(
			"list-removed.json",
			"""{"global": {"validation": {"customTrustedLists": [
				{"name": "twice", "source": "https://example.com/1.xml", "newList": 1},
				{"name": "twice", "source": "https://example.com/2.xml", "newList": 2}
			]}}}""",
		)

		repository.change {
			val lists = listOf(global.validation.customTrustedLists.last().copy(signingCertPath = "/2.pem"))
			copy(global = global.copy(validation = global.validation.copy(customTrustedLists = lists)))
		}

		json(path.readText()) shouldBe json(
			"""{"global": {"validation": {"customTrustedLists": [
				{"name": "twice", "source": "https://example.com/2.xml", "signingCertPath": "/2.pem", "newList": 2}
			]}}}""",
		)
	}

	test("an object of a list without a name is the same one while its settings are") {
		val (path, repository) = stored(
			"certificates.json",
			"""{"global": {"validation": {"trustedCertificates": [
				{"type": "CA", "path": "/1.pem", "newCertificate": 1},
				{"type": "CA", "path": "/2.pem", "newCertificate": 2}
			]}}}""",
		)

		repository.change {
			val certificates = listOf(
				TrustedCertificateRef(type = TrustedCertificateType.TSA, path = "/1.pem"),
				global.validation.trustedCertificates.last(),
			)
			copy(global = global.copy(validation = global.validation.copy(trustedCertificates = certificates)))
		}

		json(path.readText()) shouldBe json(
			"""{"global": {"validation": {"trustedCertificates": [
				{"type": "TSA", "path": "/1.pem"},
				{"type": "CA", "path": "/2.pem", "newCertificate": 2}
			]}}}""",
		)
	}

	test("a renamed profile or renewal job is a new one, and takes no unknown setting along") {
		val (path, repository) = stored(
			"renamed.json",
			"""{
				"profiles": {"work": {"name": "work", "newProfile": 1}},
				"renewalJobs": {"nightly": {"name": "nightly", "globs": ["/a.pdf"], "newJob": 2}}
			}""",
		)

		repository.change {
			copy(
				profiles = mapOf("office" to ProfileConfig("office")),
				renewalJobs = mapOf("daily" to RenewalJob("daily", listOf("/a.pdf"))),
			)
		}

		json(path.readText()) shouldBe json(
			"""{
				"profiles": {"office": {"name": "office"}},
				"renewalJobs": {"daily": {"name": "daily", "globs": ["/a.pdf"]}}
			}""",
		)
	}

	test("a profile and a renewal job may have the name of a setting with an address") {
		listOf("url", "host", "port", "source").forEach { name ->
			withClue(name) {
				val (path, repository) = stored(
					"named-$name.json",
					"""{
						"profiles": {
							"$name": {"name": "$name", "newProfile": 1},
							"work": {"name": "work", "newProfile": 2}
						},
						"renewalJobs": {
							"$name": {"name": "$name", "globs": ["/a.pdf"], "newJob": 3},
							"nightly": {"name": "nightly", "globs": ["/b.pdf"], "newJob": 4}
						}
					}""",
				)

				repository.change {
					copy(
						profiles = profiles + (name to profiles.getValue(name).copy(description = "Office")),
						renewalJobs = renewalJobs - name,
					)
				}

				json(path.readText()) shouldBe json(
					"""{
						"profiles": {
							"$name": {"name": "$name", "description": "Office", "newProfile": 1},
							"work": {"name": "work", "newProfile": 2}
						},
						"renewalJobs": {"nightly": {"name": "nightly", "globs": ["/b.pdf"], "newJob": 4}}
					}""",
				)
			}
		}
	}

	test("a profile's validation section that this version finds empty keeps the settings it does not know") {
		val (path, repository) = stored(
			"validation.json",
			"""{"profiles": {"work": {
				"name": "work",
				"validation": {
					"allowExpiredCertificate": true,
					"newValidation": 1,
					"algorithmConstraints": {"newDate": 2}
				}
			}}}""",
		)

		ManageProfileUseCase(repository, mockk()).upsert(ProfileConfig("work", description = "Office")).shouldBeRight()

		json(path.readText()) shouldBe json(
			"""{"profiles": {"work": {
				"name": "work",
				"description": "Office",
				"validation": {"newValidation": 1, "algorithmConstraints": {"newDate": 2}}
			}}}""",
		)
	}

	test("an unknown setting never replaces one the save writes, and one written as null counts as known") {
		val (path, repository) = stored(
			"null.json",
			"""{"activeProfile": null, "global": {"validation": {"checkRevocation": null, "useEuLotl": null}}}""",
		)

		repository.change {
			copy(activeProfile = "work", global = global.copy(validation = global.validation.copy(useEuLotl = false)))
		}

		repository.loadConfig().shouldBeRight().run {
			activeProfile shouldBe "work"
			global.validation.useEuLotl shouldBe false
			global.validation.checkRevocation shouldBe null
		}
		path.readText() shouldNotContain "\"activeProfile\": null"
	}

	test("an export holds none of the unknown settings, and an import keeps those of the stored configuration") {
		val secret = "newSecret"
		val (path, repository) = stored(
			"export.json",
			"""{
				"newPassword": "$secret",
				"global": {"newPath": "$secret", "crl": {"newCrl": "$secret"}},
				"profiles": {"work": {"name": "work", "newPassword": "$secret"}}
			}""",
		)
		val serializers = listOf(JsonConfigSerializer(), YamlConfigSerializer(), XmlConfigSerializer())
		val exportImport = ExportImportConfigUseCase(repository, ConfigSerializerRegistry(serializers), mockk())

		for (format in ConfigFormat.entries) {
			exportImport.exportApp(format).shouldBeRight().run {
				this shouldContain "work"
				this shouldNotContain secret
			}
			exportImport.exportGlobal(format).shouldBeRight() shouldNotContain secret
			exportImport.exportProfile("work", format).shouldBeRight() shouldNotContain secret
		}
		exportImport.importGlobal("""{"defaultHashAlgorithm": "SHA512"}""", ConfigFormat.JSON).shouldBeRight()

		json(path.readText()) shouldBe json(
			"""{
				"newPassword": "$secret",
				"global": {"defaultHashAlgorithm": "SHA512", "newPath": "$secret", "crl": {"newCrl": "$secret"}},
				"profiles": {"work": {"name": "work", "newPassword": "$secret"}}
			}""",
		)
	}
})
