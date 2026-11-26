package com.hopa.backend.console

import kotlinx.html.DL
import kotlinx.html.HTML
import kotlinx.html.TBODY
import kotlinx.html.UL
import kotlinx.html.a
import kotlinx.html.body
import kotlinx.html.classes
import kotlinx.html.div
import kotlinx.html.dd
import kotlinx.html.dl
import kotlinx.html.dt
import kotlinx.html.footer
import kotlinx.html.form
import kotlinx.html.h1
import kotlinx.html.h2
import kotlinx.html.h3
import kotlinx.html.head
import kotlinx.html.header
import kotlinx.html.img
import kotlinx.html.id
import kotlinx.html.input
import kotlinx.html.label
import kotlinx.html.li
import kotlinx.html.link
import kotlinx.html.main
import kotlinx.html.meta
import kotlinx.html.nav
import kotlinx.html.option
import kotlinx.html.p
import kotlinx.html.section
import kotlinx.html.select
import kotlinx.html.span
import kotlinx.html.table
import kotlinx.html.tbody
import kotlinx.html.td
import kotlinx.html.textArea
import kotlinx.html.th
import kotlinx.html.thead
import kotlinx.html.title
import kotlinx.html.tr
import kotlinx.html.ul
import kotlinx.html.FlowContent
import kotlinx.html.FormMethod
import kotlinx.html.InputType
import java.util.UUID

/** One device as the console renders it; presence comes from the registry. */
data class ConsoleDevice(
    val id: String,
    val platform: String,
    val name: String,
    val lastSeenAt: String?,
    val revokedAt: String?,
    val online: Boolean,
)

/** One lookup result with its masked phone, queue depth and device list. */
data class ConsoleLookupRow(
    val householdId: String,
    val memberId: String,
    val displayName: String,
    val maskedPhone: String?,
    val verified: Boolean,
    val accountStatus: String,
    val queueDepth: Int?,
    val devices: List<ConsoleDevice>,
    /** The full number, set only for an explicit reveal request. */
    val fullPhone: String? = null,
)

/** One row of the all-devices page. */
data class ConsolePhoneRow(
    val deviceId: String,
    val householdId: String,
    val platform: String,
    val name: String,
    val online: Boolean,
    val lastSeenAt: String?,
    val revoked: Boolean,
    val maskedPhone: String?,
    /** The full number, set only for the row named in a reveal request. */
    val fullPhone: String? = null,
)

/** The Overview's four stats and its six most recent devices, all from the inventory. */
data class ConsoleOverview(
    val devices: Int,
    val online: Int,
    val households: Int,
    val revoked: Int,
    val recent: List<ConsoleRecentDevice>,
)

/** One recent device on the Overview, carrying its household so it can link. */
data class ConsoleRecentDevice(
    val id: String,
    val name: String,
    val platform: String,
    val householdId: String,
    val lastSeenAt: String?,
    val online: Boolean,
    val revoked: Boolean,
)

/**
 * The chrome every authenticated page shares: build version, live DB state and
 * the signed-in admin's email. [adminEmail] is null on the sign-in page, which
 * therefore has no rail and no sign-out.
 */
data class Shell(
    val version: String,
    val db: String,
    val adminEmail: String?,
)

/**
 * The server-rendered console pages. Every value is emitted as a text node or
 * an attribute — never `unsafe` — so a display name or query containing HTML is
 * escaped. No page reads or renders a task body, task event, turn or chat.
 */
object ConsoleViews {
    fun signIn(error: Boolean, shell: Shell): HTML.() -> Unit = layout(null, "Sign in", shell) {
        section("auth-card") {
            if (error) {
                p("form-error") {
                    attributes["role"] = "alert"
                    +"Email or password is not valid"
                }
            }
            form(action = "/console/sign-in", method = FormMethod.post, classes = "form") {
                div("form-field") {
                    label("field-label") {
                        htmlFor = "email"
                        +"Email"
                    }
                    input(type = InputType.text, name = "email") {
                        id = "email"
                        classes = setOf("field-input")
                        autoComplete = "username"
                        required = true
                    }
                }
                div("form-field") {
                    label("field-label") {
                        htmlFor = "password"
                        +"Password"
                    }
                    input(type = InputType.password, name = "password") {
                        id = "password"
                        classes = setOf("field-input")
                        autoComplete = "current-password"
                        required = true
                    }
                }
                div("form-actions") {
                    input(type = InputType.submit) {
                        classes = setOf("btn", "btn-primary")
                        value = "Sign in"
                    }
                }
            }
        }
    }

    fun overview(data: ConsoleOverview, shell: Shell): HTML.() -> Unit = layout("overview", "Overview", shell) {
        div("stat-grid") {
            statCard("Devices", data.devices)
            statCard("Online now", data.online)
            statCard("Households", data.households)
            statCard("Revoked", data.revoked)
        }
        section("section") {
            h2 { +"Find a household" }
            renderLookupForm()
        }
        section("section") {
            h2 { +"Recent devices" }
            if (data.recent.isEmpty()) {
                p("empty") {
                    +"No devices yet. "
                    a(href = "/console/lookup") { +"Look up a household" }
                }
            } else {
                div("table-wrap") {
                    table {
                        thead {
                            tr {
                                th { +"Device" }
                                th { +"Platform" }
                                th { +"Status" }
                                th { +"Last seen" }
                                th { +"Household" }
                            }
                        }
                        tbody {
                            data.recent.forEach { renderRecentDeviceRow(it) }
                        }
                    }
                }
            }
        }
    }

    fun lookupForm(hint: String, shell: Shell): HTML.() -> Unit = layout("households", "Households", shell) {
        renderLookupForm(hint)
    }

    fun lookupError(query: String, message: String, shell: Shell): HTML.() -> Unit =
        layout("households", "Households", shell) {
            p("form-error") { +message }
            p { +"Query: $query" }
            renderLookupForm()
        }

    fun lookupResults(query: String, rows: List<ConsoleLookupRow>, shell: Shell): HTML.() -> Unit =
        layout("households", "Households", shell) {
            p { +"Query: $query" }
            renderLookupForm()
            if (rows.isEmpty()) {
                p("empty") { +"No matching household." }
            } else {
                rows.forEach { renderLookupRow(it) }
            }
        }

    fun device(row: ConsoleDevice, household: String, shell: Shell): HTML.() -> Unit =
        layout("devices", "Device", shell) {
            section("card") {
                h2 { +row.name }
                dl("kv") {
                    kvText("Device id", row.id, mono = true)
                    kvText("Platform", row.platform)
                    kvText("Last seen", row.lastSeenAt ?: "—", mono = true)
                    kvText("Revoked", if (row.revokedAt != null) "yes" else "no")
                    kvStatus("Status", if (row.revokedAt != null) "revoked" else if (row.online) "online" else "offline")
                }
            }
            div("split") {
                section("card") {
                    h3 { +"Diagnostics" }
                    renderDiagForm(row, household)
                }
                section("card") {
                    h3 { +"Send an action" }
                    renderActionForm(household, listOf(row), fixedDeviceId = row.id)
                }
            }
        }

    fun diagAccepted(taskId: String, trace: String, state: String, deviceId: String, shell: Shell): HTML.() -> Unit =
        layout("devices", "Diagnostic accepted", shell) {
            section("card") {
                dl("kv") {
                    kvText("Task id", taskId, mono = true)
                    kvStatus("State", state)
                    kvText("Trace", trace, mono = true)
                    kvText("Device", deviceId, mono = true)
                }
                p { a(href = "/console") { +"Back to the console" } }
            }
        }

    /** The confirmation page after an action is queued for a device. */
    fun actionAccepted(
        taskId: String,
        state: String,
        trace: String,
        target: String,
        household: String,
        shell: Shell,
    ): HTML.() -> Unit = layout("households", "Action accepted", shell) {
        section("card") {
            dl("kv") {
                kvText("Task id", taskId, mono = true)
                kvStatus("State", state)
                kvText("Trace", trace, mono = true)
                kvText("Device", target, mono = true)
            }
            p {
                a(href = "/console/lookup?query=$household") { +"Back to the household" }
                +" "
                a(href = "/console/action/$taskId?household=$household") { +"View status" }
            }
        }
    }

    /** The status page: state and trace only, never the task body or its output. */
    fun actionStatus(
        taskId: String,
        state: String,
        trace: String,
        target: String,
        household: String,
        createdAt: String,
        terminal: Boolean,
        shell: Shell,
    ): HTML.() -> Unit =
        layout("households", "Action status", shell, refreshSeconds = if (terminal) null else 3) {
            section("card") {
                dl("kv") {
                    kvText("Task id", taskId, mono = true)
                    kvStatus("State", state)
                    kvText("Trace", trace, mono = true)
                    kvText("Device", target, mono = true)
                    kvText("Created", createdAt, mono = true)
                }
                p { a(href = "/console/lookup?query=$household") { +"Back to the household" } }
            }
        }

    fun error(status: Int, message: String, shell: Shell): HTML.() -> Unit = layout(null, "Error", shell) {
        section("card") {
            h2 { +"Error $status" }
            p { +message }
        }
    }

    /** The confirmation page after an account and its household are gone. */
    fun removed(householdId: String, devices: Int, shell: Shell): HTML.() -> Unit =
        layout("households", "Account removed", shell) {
            section("card") {
                p { +"Household $householdId and its $devices device(s) are gone." }
                p { a(href = "/console") { +"Back to the console" } }
            }
        }

    /** Every device across households, with the phone masked unless revealed. */
    fun phones(rows: List<ConsolePhoneRow>, shell: Shell): HTML.() -> Unit =
        layout("devices", "Devices", shell) {
            p("summary") {
                span("mono") { +rows.count { it.online }.toString() }
                +" of "
                span("mono") { +rows.size.toString() }
                +" online"
            }
            if (rows.isEmpty()) {
                p("empty") { +"No devices." }
            } else {
                div("table-wrap") {
                    table {
                        thead {
                            tr {
                                th { +"Name" }
                                th { +"Platform" }
                                th { +"Status" }
                                th { +"Last seen" }
                                th { +"Household" }
                                th { +"Phone" }
                                th { span("sr-only") { +"Actions" } }
                            }
                        }
                        tbody {
                            rows.forEach { renderPhoneRow(it) }
                        }
                    }
                }
            }
        }

    // -- shell -----------------------------------------------------------------

    private fun layout(
        active: String?,
        titleText: String,
        shell: Shell,
        refreshSeconds: Int? = null,
        bodyBlock: FlowContent.() -> Unit,
    ): HTML.() -> Unit = {
        head {
            meta { charset = "utf-8" }
            meta { name = "viewport"; content = "width=device-width, initial-scale=1" }
            title { +"$titleText — HOPA console" }
            link { rel = "stylesheet"; href = "/console/assets/app.css"; type = "text/css" }
            link { rel = "icon"; href = "/console/assets/favicon-32.png" }
            if (refreshSeconds != null) {
                meta { httpEquiv = "refresh"; content = refreshSeconds.toString() }
            }
        }
        body {
            renderTopBar(titleText, shell)
            if (shell.adminEmail != null) {
                div("shell") {
                    renderRail(active)
                    main("main") {
                        div("content") { bodyBlock() }
                    }
                }
            } else {
                main("main main-auth") { bodyBlock() }
            }
            renderFooter()
        }
    }

    private fun FlowContent.renderTopBar(titleText: String, shell: Shell) {
        header("topbar") {
            div("topbar-inner") {
                h1("topbar-title") { +titleText }
                div("topbar-meta") {
                    span { +"v${shell.version}" }
                    span("sep") { +"·" }
                    renderDbState(shell.db)
                    if (shell.adminEmail != null) {
                        span("sep") { +"·" }
                        span { +shell.adminEmail }
                        span("sep") { +"·" }
                        form(action = "/console/sign-out", method = FormMethod.post, classes = "sign-out") {
                            input(type = InputType.submit) {
                                classes = setOf("link-button")
                                value = "Sign out"
                            }
                        }
                    }
                }
            }
        }
    }

    private fun FlowContent.renderDbState(db: String) {
        val tone = when (db) {
            "ok" -> "ok"
            "down" -> "down"
            else -> "unconfigured"
        }
        span(classes = "dbstate dbstate-$tone") {
            span("dot") {}
            +"db $db"
        }
    }

    private fun FlowContent.renderRail(active: String?) {
        nav("rail") {
            attributes["aria-label"] = "Console"
            div("rail-head") {
                img(src = "/console/assets/mark-80.png", alt = "", classes = "mark")
                span("wordmark") { +"HOPA console" }
            }
            ul("rail-nav") {
                railItem("overview", "/console", "Overview", active)
                railItem("households", "/console/lookup", "Households", active)
                railItem("devices", "/console/phones", "Devices", active)
            }
        }
    }

    private fun UL.railItem(key: String, href: String, label: String, active: String?) {
        li(classes = if (active == key) "rail-item active" else "rail-item") {
            a(href = href) {
                if (active == key) attributes["aria-current"] = "page"
                +label
            }
        }
    }

    private fun FlowContent.renderFooter() {
        footer("footer") {
            div("footer-inner") { +"HOPA console — internal support and operations." }
        }
    }

    // -- shared fragments ------------------------------------------------------

    private fun FlowContent.renderLookupForm(hint: String? = null) {
        if (hint != null) {
            p("field-hint") { +hint }
        }
        form(action = "/console/lookup", method = FormMethod.get, classes = "form") {
            label("field-label") {
                htmlFor = "query"
                +"Query (phone, member id or household id)"
            }
            div("search-row") {
                input(type = InputType.search, name = "query") {
                    id = "query"
                    classes = setOf("field-input")
                    autoComplete = "off"
                }
                input(type = InputType.submit) {
                    classes = setOf("btn", "btn-primary")
                    value = "Look up"
                }
            }
        }
    }

    private fun FlowContent.renderDiagForm(row: ConsoleDevice, household: String) {
        form(action = "/console/device/${row.id}/diag", method = FormMethod.post, classes = "form") {
            div("form-field") {
                label("field-label") {
                    htmlFor = "diag-type"
                    +"Diagnostic"
                }
                select("field-input") {
                    id = "diag-type"
                    name = "type"
                    option { value = "diag.ping"; +"Ping" }
                    option { value = "diag.state"; +"State" }
                    option { value = "diag.reset"; +"Reset" }
                }
            }
            input(type = InputType.hidden, name = "household") { value = household }
            div("form-actions") {
                input(type = InputType.submit) {
                    classes = setOf("btn", "btn-primary")
                    value = "Send"
                }
            }
        }
    }

    private fun FlowContent.renderActionForm(
        household: String,
        devices: List<ConsoleDevice>,
        fixedDeviceId: String? = null,
    ) {
        form(action = "/console/action", method = FormMethod.post, classes = "form") {
            input(type = InputType.hidden, name = "household") { value = household }
            // A fresh nonce per render: it becomes the task's messageId, so a
            // double-submit or replay returns the same row instead of running
            // the goal twice.
            input(type = InputType.hidden, name = "nonce") { value = UUID.randomUUID().toString() }
            if (fixedDeviceId != null) {
                input(type = InputType.hidden, name = "device") { value = fixedDeviceId }
            } else {
                div("form-field") {
                    label("field-label") {
                        htmlFor = "action-device"
                        +"Device"
                    }
                    select("field-input") {
                        id = "action-device"
                        name = "device"
                        devices.forEach { device ->
                            option {
                                value = device.id
                                +"${device.name} (${if (device.online) "online" else "offline"})"
                            }
                        }
                    }
                }
            }
            div("form-field") {
                label("field-label") {
                    htmlFor = "action-goal"
                    +"Action"
                }
                textArea("field-input") {
                    id = "action-goal"
                    name = "goal"
                    rows = "4"
                    maxLength = "2000"
                    required = true
                }
            }
            div("form-actions") {
                input(type = InputType.submit) {
                    classes = setOf("btn", "btn-primary")
                    value = "Send"
                }
            }
        }
    }

    private fun FlowContent.renderLookupRow(row: ConsoleLookupRow) {
        section("section") {
            h2 { +"Household" }
            div("pane-grid") {
                div("pane-8") {
                    renderHouseholdDevices(row)
                    if (row.devices.isNotEmpty()) {
                        section("card") {
                            h3 { +"Send an action" }
                            renderActionForm(row.householdId, row.devices)
                        }
                    }
                }
                div("pane-4") {
                    renderIdentityCard(row)
                    renderDangerZone(row)
                }
            }
        }
    }

    private fun FlowContent.renderHouseholdDevices(row: ConsoleLookupRow) {
        section("card") {
            h3 { +"Devices" }
            if (row.devices.isEmpty()) {
                p("empty") { +"No devices." }
            } else {
                div("table-wrap") {
                    table {
                        thead {
                            tr {
                                th { +"Device" }
                                th { +"Platform" }
                                th { +"Status" }
                                th { +"Last seen" }
                                th { span("sr-only") { +"Actions" } }
                            }
                        }
                        tbody {
                            row.devices.forEach { renderHouseholdDeviceRow(it, row.householdId) }
                        }
                    }
                }
            }
        }
    }

    private fun TBODY.renderHouseholdDeviceRow(device: ConsoleDevice, householdId: String) {
        tr {
            td {
                a(href = "/console/device/${device.id}?household=$householdId") { +device.name }
            }
            td { +device.platform }
            td { deviceStatus(device.online, device.revokedAt != null) }
            td("mono") { +(device.lastSeenAt ?: "—") }
            td {
                a(href = "/console/device/${device.id}?household=$householdId") { +"Details" }
            }
        }
    }

    private fun FlowContent.renderIdentityCard(row: ConsoleLookupRow) {
        section("card") {
            h3 { +"Identity" }
            dl("kv") {
                kvText("Household id", row.householdId, mono = true)
                kvText("Member id", row.memberId, mono = true)
                kvText("Display name", row.displayName)
                kvText("Phone", row.fullPhone ?: row.maskedPhone ?: "—")
                kvText("Verified", if (row.verified) "yes" else "no")
                kvText("Status", row.accountStatus)
                kvText("Queue depth", row.queueDepth?.toString() ?: "—")
            }
            if (row.fullPhone == null && row.maskedPhone != null) {
                p {
                    a(href = "/console/lookup?query=${row.householdId}&reveal=1") { +"Reveal number" }
                }
            }
        }
    }

    private fun FlowContent.renderDangerZone(row: ConsoleLookupRow) {
        val masked = row.maskedPhone
        if (masked != null && row.accountStatus != "none") {
            section("danger-zone") {
                h3("danger-title") { +"Remove account" }
                p {
                    +("Deletes the household, its devices, its tokens and the account. " +
                        "The phone number can register again afterwards.")
                }
                form(action = "/console/account/remove", method = FormMethod.post, classes = "form") {
                    input(type = InputType.hidden, name = "household") { value = row.householdId }
                    input(type = InputType.hidden, name = "member") { value = row.memberId }
                    div("form-field") {
                        label("field-label") {
                            htmlFor = "confirm"
                            +"Type the last four digits ($masked) to confirm"
                        }
                        input(type = InputType.text, name = "confirm") {
                            id = "confirm"
                            classes = setOf("field-input")
                            required = true
                        }
                    }
                    div("form-actions") {
                        input(type = InputType.submit) {
                            classes = setOf("btn", "btn-danger")
                            value = "Remove account"
                        }
                    }
                }
            }
        }
    }

    private fun TBODY.renderPhoneRow(row: ConsolePhoneRow) {
        tr {
            td {
                a(href = "/console/device/${row.deviceId}?household=${row.householdId}") { +row.name }
            }
            td { +row.platform }
            td { phoneStatus(row) }
            td("mono") { +(row.lastSeenAt ?: "—") }
            td {
                a(href = "/console/lookup?query=${row.householdId}") {
                    span("mono ellipsis") {
                        attributes["title"] = row.householdId
                        +row.householdId
                    }
                }
            }
            td {
                val shown = row.fullPhone ?: row.maskedPhone
                +(shown ?: "—")
                if (row.fullPhone == null && row.maskedPhone != null) {
                    +" "
                    a(href = "/console/phones?reveal=${row.deviceId}") { +"reveal" }
                }
            }
            td {
                a(href = "/console/device/${row.deviceId}?household=${row.householdId}") {
                    classes = setOf("btn", "btn-secondary")
                    +"Send action"
                }
            }
        }
    }

    private fun TBODY.renderRecentDeviceRow(device: ConsoleRecentDevice) {
        tr {
            td {
                a(href = "/console/device/${device.id}?household=${device.householdId}") { +device.name }
            }
            td { +device.platform }
            td { deviceStatus(device.online, device.revoked) }
            td("mono") { +(device.lastSeenAt ?: "—") }
            td {
                a(href = "/console/lookup?query=${device.householdId}") {
                    span("mono ellipsis") {
                        attributes["title"] = device.householdId
                        +device.householdId
                    }
                }
            }
        }
    }

    private fun FlowContent.statCard(label: String, value: Int) {
        div("stat-card") {
            span("stat-value") { +value.toString() }
            span("stat-label") { +label }
        }
    }

    private fun FlowContent.deviceStatus(online: Boolean, revoked: Boolean) {
        when {
            revoked -> status("revoked", "offline")
            online -> status("online", "live")
            else -> status("offline", "offline")
        }
    }

    private fun FlowContent.phoneStatus(row: ConsolePhoneRow) {
        when {
            row.revoked -> status("revoked", "offline")
            row.online -> status("online", "live")
            else -> status("offline", "offline")
        }
    }

    private fun FlowContent.status(word: String, tone: String) {
        span(classes = "status status-$tone") {
            span("dot") {}
            +word
        }
    }

    private fun statusTone(state: String): String = when (state) {
        "queued" -> "queued"
        "failed" -> "failed"
        "online", "done", "delivered", "acked", "progress" -> "live"
        else -> "offline"
    }

    private fun DL.kvText(label: String, value: String, mono: Boolean = false) {
        dt { +label }
        dd {
            if (mono) span("mono") { +value } else +value
        }
    }

    private fun DL.kvStatus(label: String, state: String) {
        dt { +label }
        dd { status(state, statusTone(state)) }
    }
}
