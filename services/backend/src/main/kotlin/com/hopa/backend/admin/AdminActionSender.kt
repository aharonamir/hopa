package com.hopa.backend.admin

import com.hopa.backend.ServerConfig
import com.hopa.backend.gateway.DeviceRegistry
import com.hopa.backend.log.EventLog
import com.hopa.backend.push.PushPort
import com.hopa.backend.tasks.DeviceDirectory
import com.hopa.backend.tasks.RouteResult
import com.hopa.backend.tasks.TaskRouter
import com.hopa.backend.tasks.TaskStore
import com.hopa.backend.trace.TraceRecorder
import io.ktor.http.HttpStatusCode

/**
 * The admin action sender behind the console's `POST /console/action`. It
 * mirrors [DiagSender]: the device lookup is also the tenancy check, so a
 * device outside the named household (or a directory that drifts from that
 * contract) is refused `403 E_TENANT` and no row is written. The goal's own
 * validation lives in [TaskRouter.createServerAction], whose `E_SCHEMA`
 * refusal (blank or over 2 000 characters) is reported as `422`.
 */
class AdminActionSender(
    private val devices: DeviceDirectory,
    private val tasks: TaskStore,
    private val registry: DeviceRegistry,
    private val log: EventLog,
    private val push: PushPort,
    private val traces: TraceRecorder,
) {
    sealed interface Result {
        data class Accepted(val taskId: String, val trace: String, val state: String) : Result

        data class Refused(
            val status: HttpStatusCode,
            val code: String,
            val message: String,
        ) : Result
    }

    fun send(
        adminId: String,
        deviceId: String,
        household: String,
        goal: String,
        nonce: String,
    ): Result {
        val target = devices.lookup(deviceId, household)
        if (target == null || target.householdId != household) {
            return Result.Refused(
                HttpStatusCode.Forbidden,
                "E_TENANT",
                "no such live device in this household",
            )
        }

        val router = TaskRouter(
            store = tasks,
            registry = registry,
            devices = devices,
            log = log,
            push = push,
            traces = traces,
        )
        return when (val routed = router.createServerAction(adminId, target, goal, nonce)) {
            is RouteResult.Accepted ->
                Result.Accepted(taskId = routed.task.id, trace = routed.task.trace, state = routed.task.state)

            is RouteResult.Refused ->
                Result.Refused(
                    status = if (routed.error.code == "E_SCHEMA") {
                        HttpStatusCode.UnprocessableEntity
                    } else {
                        HttpStatusCode.BadRequest
                    },
                    code = routed.error.code,
                    message = routed.error.message,
                )
        }
    }

    companion object {
        fun from(config: ServerConfig): AdminActionSender = AdminActionSender(
            devices = config.devices,
            tasks = config.tasks,
            registry = config.registry,
            log = config.log,
            push = config.push,
            traces = config.traces,
        )
    }
}
