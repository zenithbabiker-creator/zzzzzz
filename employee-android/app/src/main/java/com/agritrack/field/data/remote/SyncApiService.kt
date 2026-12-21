package com.agritrack.field.data.remote

import com.agritrack.field.BuildConfig
import com.google.gson.annotations.SerializedName
import okhttp3.OkHttpClient
import okhttp3.logging.HttpLoggingInterceptor
import retrofit2.Response
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import retrofit2.http.Body
import retrofit2.http.Header
import retrofit2.http.POST
import java.util.concurrent.TimeUnit

data class SessionTokenRequestDto(
    @SerializedName("employeeId")
    val employeeId: String,
    @SerializedName("deviceId")
    val deviceId: String,
    @SerializedName("password")
    val password: String
)

data class RefreshTokenRequestDto(
    @SerializedName("employeeId")
    val employeeId: String,
    @SerializedName("deviceId")
    val deviceId: String,
    @SerializedName("refreshToken")
    val refreshToken: String
)

data class SessionTokenResponseDto(
    @SerializedName("token")
    val token: String? = null,
    @SerializedName("refreshToken")
    val refreshToken: String? = null,
    @SerializedName("employeeId")
    val employeeId: String? = null,
    @SerializedName("employeeCode")
    val employeeCode: String? = null,
    @SerializedName("deviceId")
    val deviceId: String? = null,
    @SerializedName("fullName")
    val fullName: String? = null,
    @SerializedName("fullNameEn")
    val fullNameEn: String? = null,
    @SerializedName("fullNameAr")
    val fullNameAr: String? = null,
    @SerializedName("expiresAt")
    val expiresAt: String? = null,
    @SerializedName("refreshExpiresAt")
    val refreshExpiresAt: String? = null
)

data class LogoutResponseDto(
    @SerializedName("ok")
    val ok: Boolean,
    @SerializedName("revoked")
    val revoked: Int
)

data class SessionStartRequestDto(
    @SerializedName("sessionId")
    val sessionId: String,
    @SerializedName("deviceId")
    val deviceId: String,
    @SerializedName("startedAtIso")
    val startedAtIso: String
)

data class SessionStartResponseDto(
    @SerializedName("sessionId")
    val sessionId: String? = null,
    @SerializedName("status")
    val status: String? = null,
    @SerializedName("startedAt")
    val startedAt: String? = null
)

data class SessionStopRequestDto(
    @SerializedName("sessionId")
    val sessionId: String,
    @SerializedName("endAtIso")
    val endAtIso: String,
    @SerializedName("deviceId")
    val deviceId: String? = null,
    @SerializedName("startedAtIso")
    val startedAtIso: String? = null,
    @SerializedName("status")
    val status: String = "completed"
)

data class SessionStopResponseDto(
    @SerializedName("found")
    val found: Boolean? = null,
    @SerializedName("sessionId")
    val sessionId: String? = null,
    @SerializedName("status")
    val status: String? = null,
    @SerializedName("endedAt")
    val endedAt: String? = null
)

data class BatchSyncPayloadDto(
    @SerializedName("batchId")
    val batchId: String,
    @SerializedName("records")
    val records: List<LocationUploadDto>
)

data class LocationUploadDto(
    @SerializedName("recordId")
    val recordId: String,
    @SerializedName("sessionId")
    val sessionId: String,
    @SerializedName("employeeId")
    val employeeId: String,
    @SerializedName("deviceId")
    val deviceId: String,
    @SerializedName("latitude")
    val latitude: Double,
    @SerializedName("longitude")
    val longitude: Double,
    @SerializedName("capturedAtIso")
    val capturedAtIso: String,
    @SerializedName("capturedAtEpochMs")
    val capturedAtEpochMs: Long,
    @SerializedName("dateStr")
    val dateStr: String,
    @SerializedName("hour")
    val hour: Int,
    @SerializedName("minute")
    val minute: Int,
    @SerializedName("second")
    val second: Int,
    @SerializedName("accuracyMeters")
    val accuracyMeters: Float,
    @SerializedName("provider")
    val provider: String,
    @SerializedName("batteryPercent")
    val batteryPercent: Int?
)

data class RejectedRecordDto(
    @SerializedName("recordId")
    val recordId: String? = null,
    @SerializedName("code")
    val code: String? = null,
    @SerializedName("reason")
    val reason: String? = null
)

data class BatchSyncAckDto(
    @SerializedName("batchId")
    val batchId: String? = null,
    @SerializedName("serverReceivedAt")
    val serverReceivedAt: String? = null,
    @SerializedName("acceptedIds")
    val acceptedIds: List<String?>? = null,
    @SerializedName("duplicateIds")
    val duplicateIds: List<String?>? = null,
    @SerializedName("rejectedRecords")
    val rejectedRecords: List<RejectedRecordDto?>? = null,
    @SerializedName("totalPersistedForEmployee")
    val totalPersistedForEmployee: Int? = null
)

interface SyncApiService {
    @POST("api/auth/session-token")
    suspend fun requestSessionToken(
        @Body payload: SessionTokenRequestDto
    ): Response<SessionTokenResponseDto>

    @POST("api/auth/refresh")
    suspend fun refreshSessionToken(
        @Body payload: RefreshTokenRequestDto
    ): Response<SessionTokenResponseDto>

    @POST("api/auth/logout")
    suspend fun logoutSession(
        @Header("Authorization") bearerToken: String
    ): Response<LogoutResponseDto>

    @POST("api/sessions/start")
    suspend fun startSession(
        @Header("Authorization") bearerToken: String,
        @Body payload: SessionStartRequestDto
    ): Response<SessionStartResponseDto>

    @POST("api/sessions/stop")
    suspend fun stopSession(
        @Header("Authorization") bearerToken: String,
        @Body payload: SessionStopRequestDto
    ): Response<SessionStopResponseDto>

    @POST("api/sync/batch")
    suspend fun uploadBatch(
        @Header("Authorization") bearerToken: String,
        @Body payload: BatchSyncPayloadDto,
        @Header(SyncCapabilities.HEADER_NAME) syncCapabilities: String? = null
    ): Response<BatchSyncAckDto>

    companion object {
        fun create(baseUrl: String): SyncApiService {
            val logging = HttpLoggingInterceptor().apply {
                level = if (BuildConfig.DEBUG) {
                    HttpLoggingInterceptor.Level.BASIC
                } else {
                    HttpLoggingInterceptor.Level.NONE
                }
                redactHeader("Authorization")
            }

            val client = OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
                .addInterceptor(logging)
                .build()

            return Retrofit.Builder()
                .baseUrl(baseUrl)
                .client(client)
                .addConverterFactory(GsonConverterFactory.create())
                .build()
                .create(SyncApiService::class.java)
        }
    }
}
