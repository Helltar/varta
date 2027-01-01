package com.helltar.varta

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class ConfigTest {

    @Test
    fun `a well-formed token is taken as it is`() {
        assertEquals("123456:AAbb_cc-dd", requireBotToken("123456:AAbb_cc-dd"))
    }

    @Test
    fun `a malformed token is refused without being quoted`() {
        for (token in listOf("\"123:secret\"", "123:secret and more", "secret", "123:")) {
            val failure = assertFailsWith<IllegalArgumentException> { requireBotToken(token) }

            assertFalse("secret" in failure.message.orEmpty())
        }
    }
}
