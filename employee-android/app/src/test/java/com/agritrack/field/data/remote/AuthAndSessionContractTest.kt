package com.agritrack.field.data.remote

import com.google.gson.Gson
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AuthAndSessionContractTest {

    private val gson = Gson()

    @Test
    fun `login request JSON serializes password and omits passcode`() {
        val dto = SessionTokenRequestDto(
            employeeId = "EMP-001",
            deviceId = "DEV-001",
            password = "secret-password"
        )

        val jsonText = gson.toJson(dto)
        val obj = JsonParser.parseString(jsonText).asJsonObject

        assertTrue(obj.has("password"))
        assertFalse(obj.has("passcode"))
        assertEquals("secret-password", obj.get("password").asString)
        assertEquals("EMP-001", obj.get("employeeId").asString)
        assertEquals("DEV-001", obj.get("deviceId").asString)
    }

    @Test
    fun `session stop request JSON serializes endAtIso and omits endedAtIso`() {
        val dto = SessionStopRequestDto(
            sessionId = "sess-123",
            endAtIso = "2026-12-03T12:00:00Z",
            deviceId = "DEV-001",
            startedAtIso = "2026-12-03T10:00:00Z",
            status = "completed"
        )

        val jsonText = gson.toJson(dto)
        val obj = JsonParser.parseString(jsonText).asJsonObject

        assertTrue(obj.has("endAtIso"))
        assertFalse(obj.has("endedAtIso"))
        assertEquals("2026-12-03T12:00:00Z", obj.get("endAtIso").asString)
        assertEquals("sess-123", obj.get("sessionId").asString)
        assertEquals("DEV-001", obj.get("deviceId").asString)
        assertEquals("2026-12-03T10:00:00Z", obj.get("startedAtIso").asString)
        assertEquals("completed", obj.get("status").asString)
    }

    @Test
    fun `valid UUID employee ID input is accepted and normalized consistently`() {
        val raw = "  550E8400-E29B-41D4-A716-446655440000  "
        val normalized = EmployeeAuthValidator.normalizeAndValidateEmployeeIdentifier(raw)

        assertEquals("550e8400-e29b-41d4-a716-446655440000", normalized)
        assertTrue(EmployeeAuthValidator.isValidEmployeeIdentifier("a1b2c3d4-e5f6-47a8-9b0c-1234567890ab"))
    }

    @Test
    fun `valid EMP employeeCode input is accepted and normalized to uppercase`() {
        assertEquals(
            "EMP-001",
            EmployeeAuthValidator.normalizeAndValidateEmployeeIdentifier("  emp-001 ")
        )
        assertEquals(
            "EMP-FIELD-42",
            EmployeeAuthValidator.normalizeAndValidateEmployeeIdentifier("EMP-Field-42")
        )
    }

    @Test
    fun `valid AG employeeCode input is accepted and normalized to uppercase`() {
        assertEquals(
            "AG-001",
            EmployeeAuthValidator.normalizeAndValidateEmployeeIdentifier(" ag-001  ")
        )
        assertEquals(
            "AG-NORTH-09",
            EmployeeAuthValidator.normalizeAndValidateEmployeeIdentifier("AG-North-09")
        )
    }

    @Test
    fun `invalid employee ID inputs are rejected`() {
        val invalidInputs = listOf(
            "",
            "   ",
            "EMP-",
            "AG-",
            "USER-001",
            "EMP 001",
            "EMP-001;DROP",
            "550e8400-e29b-41d4-a716-44665544000", // too short
            "550e8400-e29b-41d4-a716-44665544000g", // non-hex char
            "550e8400e29b41d4a716446655440000" // missing hyphens
        )

        invalidInputs.forEach { input ->
            assertNull("Expected '$input' to be rejected", EmployeeAuthValidator.normalizeAndValidateEmployeeIdentifier(input))
            assertFalse(EmployeeAuthValidator.isValidEmployeeIdentifier(input))
        }
    }

    @Test
    fun `session token response maps employeeId and employeeCode separately without overwriting canonical employeeId`() {
        val json = """
            {
              "token": "jwt-token-123",
              "refreshToken": "refresh-token-456",
              "employeeId": "550e8400-e29b-41d4-a716-446655440000",
              "employeeCode": "EMP-001",
              "deviceId": "DEV-001",
              "expiresAt": "2026-12-04T12:00:00Z",
              "refreshExpiresAt": "2027-01-17T12:00:00Z",
              "fullName": "Ahmed Ali",
              "fullNameEn": "Ahmed Ali En"
            }
        """.trimIndent()

        val dto = gson.fromJson(json, SessionTokenResponseDto::class.java)
        assertNotNull(dto)
        assertEquals("550e8400-e29b-41d4-a716-446655440000", dto.employeeId)
        assertEquals("EMP-001", dto.employeeCode)
        assertEquals("Ahmed Ali", dto.fullName)
        assertEquals("Ahmed Ali En", dto.fullNameEn)

        val entity = dto.toEmployeeEntity()
        // Canonical UUID employeeId must never be overwritten with employeeCode
        assertEquals("550e8400-e29b-41d4-a716-446655440000", entity.employeeId)
        assertEquals("EMP-001", entity.employeeNumber)
        assertEquals("Ahmed Ali En", entity.fullNameEn)
        assertEquals("Ahmed Ali", entity.fullNameAr)
        assertEquals("DEV-001", entity.assignedDeviceId)
    }

    @Test
    fun `session token response falls back to fullName when fullNameEn is absent and preserves null employeeCode safely`() {
        val json = """
            {
              "token": "jwt-token-123",
              "refreshToken": "refresh-token-456",
              "employeeId": "550e8400-e29b-41d4-a716-446655440000",
              "deviceId": "DEV-001",
              "expiresAt": "2026-12-04T12:00:00Z",
              "fullName": "Sara Hassan"
            }
        """.trimIndent()

        val dto = gson.fromJson(json, SessionTokenResponseDto::class.java)
        val entity = dto.toEmployeeEntity()

        assertEquals("550e8400-e29b-41d4-a716-446655440000", entity.employeeId)
        assertEquals("", entity.employeeNumber)
        assertEquals("Sara Hassan", entity.fullNameEn)
        assertEquals("Sara Hassan", entity.fullNameAr)
    }
}
