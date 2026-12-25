package cz.pizavo.omnisign.data.serializer

import com.fasterxml.jackson.annotation.JsonInclude
import cz.pizavo.omnisign.domain.model.config.enums.ConfigFormat
import tools.jackson.databind.SerializationFeature
import tools.jackson.databind.module.SimpleModule
import tools.jackson.dataformat.xml.XmlFactory
import tools.jackson.dataformat.xml.XmlMapper
import tools.jackson.dataformat.xml.XmlWriteFeature

/**
 * [cz.pizavo.omnisign.domain.port.ConfigSerializer] implementation for XML format.
 *
 * Uses Jackson's [XmlMapper] with pretty-printing enabled and null values excluded from output.
 * Excluding nulls prevents empty XML elements from causing deserialization failures when
 * the corresponding Kotlin field has a non-nullable primitive type with a default value.
 *
 * An empty set is written as an empty element, which reaches the reader as an empty string.
 * [XmlMapper] turns that into an empty collection, but left alone Jackson binds a [Set] of enum
 * constants to an `EnumSet`, whose deserializer skips that rule and refuses the string. Mapping [Set]
 * to [LinkedHashSet] keeps every set on the general collection path, so an exported
 * `<disabledHashAlgorithms/>` reads back.
 *
 * A map key becomes the name of the element that holds its value, so the factory encodes a key that
 * is not an element name, such as a profile name with a space, through [ConfigXmlNameProcessor] and
 * decodes it again on reading. In Jackson's defaults, two names never reach that processor. The empty
 * name marks the text of an element, so what it stood for was written without an element, and the import
 * refused the export or read other names. [TEXT_NAME] marks the text instead. And `xsi:type` is written
 * as an attribute, which fails the export when its value is a text and another entry of the map comes
 * first, so that is turned off. The reader still knows it, for an export an older build wrote.
 */
class XmlConfigSerializer : JacksonConfigSerializer(
	mapperBuilder = XmlMapper.builder(
		XmlFactory.builder()
			.xmlNameProcessor(ConfigXmlNameProcessor())
			.disable(XmlWriteFeature.AUTO_DETECT_XSI_TYPE)
			.build()
	)
		.nameForTextElement(TEXT_NAME)
		.enable(SerializationFeature.INDENT_OUTPUT)
		.changeDefaultPropertyInclusion { JsonInclude.Value.construct(JsonInclude.Include.NON_NULL, JsonInclude.Include.NON_NULL) }
		.addModule(SimpleModule().addAbstractTypeMapping(Set::class.java, LinkedHashSet::class.java))
) {
	override val format: ConfigFormat = ConfigFormat.XML

	private companion object {
		/**
		 * The name Jackson gives the text an element holds beside its child elements. It is a separator
		 * character, which no key of a configuration is, and blank, as the reader takes such text for no
		 * property.
		 */
		const val TEXT_NAME = "\u001F"
	}
}

