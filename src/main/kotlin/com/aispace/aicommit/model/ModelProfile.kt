package com.aispace.aicommit.model

import java.util.UUID

// Default-arg mutable fields are required for IntelliJ XmlSerializer persistence.
data class ModelProfile(
    var id: String = UUID.randomUUID().toString(),
    var name: String = "",
    var baseUrl: String = "https://api.openai.com/v1",
    var model: String = "",
)
