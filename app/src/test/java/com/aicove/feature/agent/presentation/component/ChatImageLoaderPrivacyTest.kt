package com.aicove.feature.agent.presentation.component

import com.aicove.core.ui.ImageSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class ChatImageLoaderPrivacyTest {
    @Test
    fun base64ImageLogLabelDoesNotIncludeImagePayload() {
        val secretPayload = "sensitive-image-payload"
        val label = imageSourceLogLabel(ImageSource.Base64(secretPayload))
        assertEquals("base64", label)
        assertFalse(label.contains(secretPayload))
    }
}
