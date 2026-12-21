package com.agritrack.field.data.remote

import com.agritrack.field.data.local.entity.EmployeeEntity

/**
 * Pure validation and mapping helpers for employee authentication identifiers and responses.
 * Keeps the backend's canonical `employeeId` (UUID or server canonical ID) strictly separate
 * from `employeeCode` (human-readable code such as `EMP-001` or `AG-001`).
 */
object EmployeeAuthValidator {
    private val EMPLOYEE_CODE_REGEX = Regex("^(EMP|AG)-[A-Z0-9-]{1,32}$")
    private val UUID_REGEX = Regex(
        "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$"
    )

    fun normalizeAndValidateEmployeeIdentifier(rawInput: String): String? {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) {
            return null
        }
        if (UUID_REGEX.matches(trimmed)) {
            return trimmed.lowercase()
        }
        val upper = trimmed.uppercase()
        if (EMPLOYEE_CODE_REGEX.matches(upper)) {
            return upper
        }
        return null
    }

    fun isValidEmployeeIdentifier(rawInput: String): Boolean =
        normalizeAndValidateEmployeeIdentifier(rawInput) != null
}

fun SessionTokenResponseDto.toEmployeeEntity(): EmployeeEntity {
    val canonicalEmployeeId = employeeId?.trim().orEmpty()
    val separateEmployeeCode = employeeCode?.trim()?.takeIf { it.isNotEmpty() }
    val resolvedFullName = fullName?.trim()?.takeIf { it.isNotEmpty() }
    val resolvedNameEn = fullNameEn?.trim()?.takeIf { it.isNotEmpty() }
        ?: resolvedFullName
        ?: separateEmployeeCode
        ?: canonicalEmployeeId
    val resolvedNameAr = fullNameAr?.trim()?.takeIf { it.isNotEmpty() }
        ?: resolvedFullName
        ?: resolvedNameEn

    return EmployeeEntity(
        employeeId = canonicalEmployeeId,
        fullNameEn = resolvedNameEn,
        fullNameAr = resolvedNameAr,
        employeeNumber = separateEmployeeCode ?: "",
        assignedDeviceId = deviceId?.trim().orEmpty(),
        accountStatus = "active",
        sessionStatus = "IDLE"
    )
}
