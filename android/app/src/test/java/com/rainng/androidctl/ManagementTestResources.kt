package com.rainng.androidctl

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

internal fun managementTestStrings(resourceDirectory: String = "values"): (Int) -> String {
    val resourceFile = File("src/main/res/$resourceDirectory/strings.xml")
    val document = resourceFile.inputStream().use { DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(it) }
    val elements = document.getElementsByTagName("string")
    val strings =
        (0 until elements.length).associate { index ->
            val element = elements.item(index)
            element.attributes.getNamedItem("name").nodeValue to element.textContent.replace("\\'", "'")
        }
    val namesById = R.string::class.java.fields.associate { it.getInt(null) to it.name }
    return { resourceId -> strings.getValue(namesById.getValue(resourceId)) }
}
