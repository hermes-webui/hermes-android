package com.hermeswebui.android.background

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.SystemClock
import android.webkit.CookieManager
import androidx.activity.ComponentActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import com.google.common.truth.Truth.assertThat
import com.hermeswebui.android.R
import com.hermeswebui.android.core.security.UrlPolicy
import com.hermeswebui.android.core.security.WebTrustPolicy
import com.hermeswebui.android.data.AppSettings
import com.hermeswebui.android.data.SettingsRepository
import com.hermeswebui.android.ui.MainUiState
import com.hermeswebui.android.notification.HermesNotificationPresenter
import com.hermeswebui.android.notification.HermesNotificationSlot
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.json.JSONObject
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Exercises the production coordinator and Android service, not a mocked start intent.
 * Uses a debug test activity for real lifecycle transitions plus explicit coordinator events.
 * No real WebUI or MainActivity settings are changed.
 */
@RunWith(AndroidJUnit4::class)
class HermesSessionMonitorInstrumentationTest {
    @get:Rule
    val notificationPermission: GrantPermissionRule =
        GrantPermissionRule.grant("android.permission.POST_NOTIFICATIONS")

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context get() = instrumentation.targetContext
    private val notifications get() = context.getSystemService(NotificationManager::class.java)
    private lateinit var fixture: SessionServer
    private lateinit var coordinator: HermesForegroundServiceCoordinator
    private lateinit var state: MainUiState
    private var createdChannel = false
    private var canceledRetries = 0
    private val cookieName = "issue123_instrumentation"

    @Before
    fun setUp() {
        // Android 12+ otherwise disallows a test process starting an FGS without a visible activity.
        instrumentation.uiAutomation.adoptShellPermissionIdentity(
            "android.permission.START_FOREGROUND_SERVICES_FROM_BACKGROUND"
        )
        createdChannel = notifications.getNotificationChannel(CHANNEL_ID) == null
        if (createdChannel) {
            notifications.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Hermes instrumentation", NotificationManager.IMPORTANCE_LOW)
            )
        }
        fixture = SessionServer()
        val settings = AppSettings(
            serverUrl = fixture.baseUrl,
            dashboardUrl = "${fixture.baseUrl}/dashboard",
            allowedHosts = setOf("127.0.0.1"),
            isConfigured = true
        )
        val trust = WebTrustPolicy(
            UrlPolicy(settings.allowedHosts), settings.serverUrl, settings.dashboardUrl
        )
        coordinator = HermesForegroundServiceCoordinator(
            context, SettingsRepository(context), trust::isTrustedNotificationTarget,
            { canceledRetries++ }, { error("Debug logging must remain disabled") }
        )
        state = MainUiState(
            settings = settings,
            currentUrl = "${fixture.baseUrl}/session/regression-123",
            backgroundReconnectEnabled = true,
            sseTransportEnabled = true
        )
        onMain {
            CookieManager.getInstance().setCookie(
                fixture.baseUrl, "$cookieName=synthetic-only; Path=/"
            )
            CookieManager.getInstance().flush()
        }
        HermesReconnectService.stop(context)
        HermesNotificationSlot.setOpen(context, null)
        HermesNotificationSlot.dismiss(context, HermesNotificationSlot.currentMessageToken())
        eventually("Previous monitor removed") { notification() == null }
        // Keep separate fixtures out of Android's per-package notification update rate window.
        SystemClock.sleep(1_100)
    }

    @After
    fun tearDown() {
        try {
            if (::coordinator.isInitialized) onMain { coordinator.onActivityResumed() }
            HermesReconnectService.stop(context)
            HermesNotificationSlot.setOpen(context, null)
            HermesNotificationSlot.dismiss(context, HermesNotificationSlot.currentMessageToken())
            eventually("Monitor notification removed during cleanup") { notification() == null }
            if (::fixture.isInitialized) {
                onMain {
                    CookieManager.getInstance().setCookie(
                        fixture.baseUrl, "$cookieName=; Max-Age=0; Path=/"
                    )
                    CookieManager.getInstance().flush()
                }
                fixture.close()
            }
            if (createdChannel) notifications.deleteNotificationChannel(CHANNEL_ID)
        } finally {
            instrumentation.uiAutomation.dropShellPermissionIdentity()
        }
    }

    @Test
    fun terminalFailureReplacesOldMessageAndSurvivesStreamShutdown() {
        onMain { coordinator.onActivityStopped(state, activityVisible = false) }
        val stream = fixture.awaitStream(0)
        awaitNotification()
        HermesNotificationPresenter(context, CHANNEL_ID) { it == state.currentUrl }.showNotification(
            JSONObject().put("title", "Older answer").put("options", JSONObject().put("body", "Old message")),
            state.currentUrl, state.settings.serverUrl
        )
        awaitNotification("Old message")
        SystemClock.sleep(1_100)
        stream.event("turn_failed", """{"error":"Synthetic terminal failure"}""")
        awaitNotification("Hermes reported an error: Synthetic terminal failure")
        eventually("Terminal result remains after foreground teardown") {
            notification()?.flags?.and(Notification.FLAG_ONGOING_EVENT) == 0
        }
        assertThat(notification()?.actions?.map { it.title.toString() }).containsExactly("Settings")
    }

    @Test
    fun browserAlertsCannotHidePendingApprovalOrOfferReplyOverIt() {
        onMain { coordinator.onActivityStopped(state, activityVisible = false) }
        val stream = fixture.awaitStream(0)
        awaitNotification()
        stream.event(
            "approval_required",
            """{"approval_id":"approval-priority","description":"Choose before continuing","choices":["once","deny"]}"""
        )
        awaitNotification("Choose before continuing")
        val presenter = HermesNotificationPresenter(context, CHANNEL_ID) { it == state.currentUrl }
        presenter.showNotification(
            JSONObject().put("title", "Agent").put("replyProfile", "work")
                .put("replySessionId", "regression-123")
                .put("options", JSONObject().put("body", "Browser alert")),
            state.currentUrl, state.settings.serverUrl
        )
        SystemClock.sleep(300)
        assertThat(notification()?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString())
            .isEqualTo("Choose before continuing")
        assertThat(notification()?.actions?.map { it.title.toString() })
            .containsExactly("Allow once", "Deny", "Settings").inOrder()
        onMain { coordinator.onActivityResumed() }
        assertThat(stream.closed.await(8, TimeUnit.SECONDS)).isTrue()
        val remaining = awaitNotification("Browser alert")
        assertThat(remaining.actions.map { it.title.toString() }).containsExactly("Settings")
    }

    @Test
    fun browserMessageSharesForegroundServiceEntryAndSurvivesItsTeardown() {
        onMain { coordinator.onActivityStopped(state, activityVisible = false) }
        val stream = fixture.awaitStream(0)
        awaitNotification()
        val messageUrl = "${fixture.baseUrl}/session/other-conversation"
        val presenter = HermesNotificationPresenter(context, CHANNEL_ID) { it == messageUrl }
        presenter.showNotification(
            JSONObject().put("title", "Agent").put("replyProfile", "work")
                .put("replySessionId", "other-conversation")
                .put("options", JSONObject().put("body", "Latest answer")),
            messageUrl, state.settings.serverUrl
        )
        val message = awaitNotification("Latest answer")
        assertThat(message.actions.map { it.title.toString() }).containsExactly("Reply", "⚙").inOrder()
        assertThat(message.flags and Notification.FLAG_ONGOING_EVENT).isNotEqualTo(0)
        assertThat(notifications.activeNotifications.count { it.id == NOTIFICATION_ID }).isEqualTo(1)
        val postedAt = notifications.activeNotifications.single { it.id == NOTIFICATION_ID }.postTime
        SystemClock.sleep(1_100)
        stream.event("activity_summary", """{"summary":"Older monitoring status"}""")
        SystemClock.sleep(300)
        assertThat(notification()?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()).isEqualTo("Latest answer")
        assertThat(notifications.activeNotifications.single { it.id == NOTIFICATION_ID }.postTime).isEqualTo(postedAt)
        onMain { coordinator.onActivityResumed() }
        assertThat(stream.closed.await(8, TimeUnit.SECONDS)).isTrue()
        eventually("Reply survives service teardown without ongoing flag") {
            val current = notification()
            current?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString() == "Latest answer" &&
                current.flags and Notification.FLAG_ONGOING_EVENT == 0
        }
        assertThat(notification()?.actions?.map { it.title.toString() }).containsExactly("Reply", "⚙").inOrder()
        assertThat(notification()!!.flags and Notification.FLAG_ONLY_ALERT_ONCE).isNotEqualTo(0)
        var launched: com.hermeswebui.android.MainActivity? = null
        try {
            notification()!!.contentIntent.send()
            eventually("Actual tap delivered to MainActivity") {
                onMain {
                    launched = androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry.getInstance()
                        .getActivitiesInStage(androidx.test.runner.lifecycle.Stage.RESUMED)
                        .filterIsInstance<com.hermeswebui.android.MainActivity>().firstOrNull()
                }
                launched != null
            }
            assertThat(launched!!.intent.getStringExtra(HermesNotificationPresenter.EXTRA_NOTIFICATION_URL)).isEqualTo(messageUrl)
            assertThat(launched!!.intent.getStringExtra(HermesNotificationSlot.EXTRA_TOKEN)).isNotNull()
        } finally {
            onMain { launched?.finish() }
        }
    }

    @Test
    fun trustedSession_backgroundStartsAuthenticatedStreamAndRealApprovalActions_resumeClosesSocket() {
        onMain { coordinator.onActivityStopped(state, activityVisible = false) }
        val stream = fixture.awaitStream(0)
        assertStream(stream, "regression-123")
        val initial = awaitNotification()
        assertThat(initial.flags and Notification.FLAG_ONGOING_EVENT).isNotEqualTo(0)
        assertThat(initial.visibility).isEqualTo(Notification.VISIBILITY_PRIVATE)
        assertThat(initial.publicVersion).isNotNull()

        stream.event("activity_summary", """{"summary":"Synthetic agent is examining files"}""")
        awaitNotification("Synthetic agent is examining files")
        stream.event(
            "approval_required",
            """{"approval_id":"approval-123","description":"Allow synthetic tool?","choices":["once","deny"]}"""
        )
        val approval = awaitNotification("Allow synthetic tool?")
        assertThat(approval.actions.map { it.title.toString() }).containsExactly("Allow once", "Deny", "Settings").inOrder()
        approval.actions.first().actionIntent.send()
        val pending = fixture.awaitRequest("/api/approval/pending")
        val response = fixture.awaitRequest("/api/approval/respond")
        assertThat(pending.target).isEqualTo("/api/approval/pending?session_id=regression-123")
        assertThat(pending.headers["cookie"]).contains("$cookieName=synthetic-only")
        assertThat(response.method).isEqualTo("POST")
        assertThat(response.headers["cookie"]).contains("$cookieName=synthetic-only")
        val payload = JSONObject(response.body)
        assertThat(payload.getString("session_id")).isEqualTo("regression-123")
        assertThat(payload.getString("approval_id")).isEqualTo("approval-123")
        assertThat(payload.getString("choice")).isEqualTo("once")
        assertThat(fixture.requests.indexOf(pending)).isLessThan(fixture.requests.indexOf(response))
        eventually("Approval confirmation has no stale action") {
            val current = notification()
            current?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString() ==
                context.getString(R.string.approval_notification_sent, "Allow once") &&
                approvalActions(current).isEmpty()
        }
        onMain { coordinator.onActivityResumed() }
        eventually("Resume removes the ongoing notification") { notification() == null }
        assertThat(stream.closed.await(8, TimeUnit.SECONDS)).isTrue()
        assertThat(canceledRetries).isEqualTo(1)
    }

    @Test
    fun monitorNotification_settingsActionOpensNativeSettingsRoute() {
        onMain { coordinator.onActivityStopped(state, activityVisible = false) }
        fixture.awaitStream(0)
        val settingsTitle = context.getString(R.string.reconnect_notification_action_settings)
        awaitNotification().actions.single { it.title.toString() == settingsTitle }.actionIntent.send()
        var launched: android.app.Activity? = null
        try {
            eventually("Settings action opens MainActivity on the recovery route") {
                onMain {
                    launched = androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry.getInstance()
                        .getActivitiesInStage(androidx.test.runner.lifecycle.Stage.RESUMED)
                        .firstOrNull { it is com.hermeswebui.android.MainActivity }
                }
                launched?.intent?.data == com.hermeswebui.android.launcher.AppShortcuts.SETTINGS_URI
            }
        } finally {
            onMain { launched?.finish() }
        }
    }

    @Test
    fun mountedEncodedSession_isDecodedOnceAndKeepsAppPrefix() {
        state = state.copy(
            settings = state.settings.copy(serverUrl = "${fixture.baseUrl}/mounted/hermes"),
            currentUrl = "${fixture.baseUrl}/mounted/hermes/session/id%2Fpart%252Ftail%2Bplus"
        )
        onMain { coordinator.onActivityStopped(state, activityVisible = false) }
        assertStream(fixture.awaitStream(0), "id/part%2Ftail+plus", "/mounted/hermes")
    }

    @Test
    fun foregroundDisabledTransportAndUntrustedRoutes_doNotStartSessionMonitor() {
        val rejected = listOf(
            state to true,
            state.copy(backgroundReconnectEnabled = false) to false,
            state.copy(sseTransportEnabled = false) to false,
            state.copy(currentUrl = "${fixture.baseUrl}/settings") to false,
            state.copy(currentUrl = "${fixture.baseUrl}/regression-123") to false,
            state.copy(currentUrl = "${fixture.baseUrl}/session/id/details") to false,
            state.copy(currentUrl = "https://provider.invalid/session/provider-id") to false,
            state.copy(currentUrl = "${fixture.baseUrl}/dashboard/session/dashboard-id") to false,
            state.copy(currentUrl = "http://127.0.0.1:1/session/wrong-origin") to false
        )
        rejected.forEach { (candidate, visible) ->
            onMain { coordinator.onUiStateChanged(candidate, visible) }
            SystemClock.sleep(300)
            assertThat(notification()).isNull()
            assertThat(fixture.requests).isEmpty()
        }
    }

    @Test
    fun repeatedBackgroundResumeCycles_reopenStreamAndApplySettingsTeardown() {
        repeat(3) { index ->
            onMain { coordinator.onActivityStopped(state, activityVisible = false) }
            val stream = fixture.awaitStream(index)
            assertStream(stream, "regression-123")
            awaitNotification()
            if (index == 1) {
                onMain {
                    coordinator.onUiStateChanged(state.copy(backgroundReconnectEnabled = false), false)
                }
            } else if (index == 2) {
                onMain {
                    coordinator.onUiStateChanged(state.copy(sseTransportEnabled = false), false)
                }
            } else {
                onMain { coordinator.onActivityResumed() }
            }
            eventually("Cycle $index removes notification") { notification() == null }
            assertThat(stream.closed.await(8, TimeUnit.SECONDS)).isTrue()
        }
    }

    @Test
    fun terminalAndEof_selfStopThenResumeAllowsAnotherBackgroundMonitor() {
        repeat(3) { index ->
            onMain { coordinator.onActivityStopped(state, activityVisible = false) }
            val stream = fixture.awaitStream(index)
            awaitNotification()
            if (index == 0) {
                stream.event("turn_completed", """{"summary":"Synthetic turn finished"}""")
                awaitNotification("Synthetic turn finished")
                eventually("Completion remains without a foreground service") {
                    notification()?.flags?.and(Notification.FLAG_ONGOING_EVENT) == 0
                }
                notification()!!.deleteIntent.send()
            } else {
                stream.socket.close()
            }
            eventually("Dismissed terminal or EOF removes notification") { notification() == null }
            assertThat(stream.closed.await(8, TimeUnit.SECONDS)).isTrue()
            onMain { coordinator.onActivityResumed() }
        }
    }

    @Test
    fun reconnectWithoutSession_transitionsToTrustedSessionWithoutActivityResume() {
        onMain {
            coordinator.onActivityStopped(
                state.copy(currentUrl = fixture.baseUrl, isReconnecting = true), false
            )
        }
        awaitNotification()
        assertThat(fixture.streams).isEmpty()
        onMain { coordinator.onUiStateChanged(state, activityVisible = false) }
        assertStream(fixture.awaitStream(0), "regression-123")
    }

    @Test
    fun reconnectStream_disconnectRestartsWithoutActivityResume() {
        onMain {
            coordinator.onActivityStopped(
                state.copy(isReconnecting = true),
                activityVisible = false
            )
        }
        val first = fixture.awaitStream(0)
        awaitNotification()
        first.socket.close()
        assertStream(fixture.awaitStream(1), "regression-123")
        assertThat(first.closed.await(8, TimeUnit.SECONDS)).isTrue()
    }

    @Test
    fun pendingApprovalPoll_discoversApprovalWhenSessionStreamHasNoApprovalEvent() {
        fixture.pendingApprovalPollEnabled = true
        fixture.pendingApprovalResponse = """
            {"pending":{"approval_id":"approval-poll","session_id":"regression-123","description":"Hermes needs your approval to continue.","choices":["once","deny"]},"pending_count":1}
        """.trimIndent()
        onMain { coordinator.onActivityStopped(state, activityVisible = false) }
        fixture.awaitRequest("/api/approval/pending")
        awaitNotification("Hermes needs your approval to continue.")
        assertThat(approvalActions(notification()).size).isEqualTo(2)
    }

    @Test
    fun realActivityStopAndResume_startAndTearDownMonitorWithoutBackgroundStartExemption() {
        instrumentation.uiAutomation.dropShellPermissionIdentity()
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.lifecycle.addObserver(object : DefaultLifecycleObserver {
                    override fun onResume(owner: LifecycleOwner) {
                        coordinator.onActivityResumed()
                    }

                    override fun onStop(owner: LifecycleOwner) {
                        coordinator.onActivityStopped(state, activityVisible = false)
                    }
                })
                coordinator.onUiStateChanged(state, activityVisible = true)
            }
            assertThat(fixture.streams).isEmpty()
            scenario.moveToState(Lifecycle.State.CREATED)
            val stream = fixture.awaitStream(0)
            assertStream(stream, "regression-123")
            awaitNotification()
            scenario.moveToState(Lifecycle.State.RESUMED)
            eventually("Actual resume tears down notification") { notification() == null }
            assertThat(stream.closed.await(8, TimeUnit.SECONDS)).isTrue()
            // Prevent the host's destruction from starting another monitor in onStop.
            scenario.onActivity { state = state.copy(backgroundReconnectEnabled = false) }
        }
    }

    @Test
    fun backgroundSessionChange_replacesStreamAndClearsPreviousApprovalAndPrivacy() {
        onMain { coordinator.onActivityStopped(state.copy(backgroundActivityFullTextEnabled = true), false) }
        val previous = fixture.awaitStream(0)
        previous.event(
            "approval_required",
            """{"approval_id":"approval-123","description":"Old session approval","choices":["once","deny"]}"""
        )
        assertThat(awaitNotification("Old session approval").visibility)
            .isEqualTo(Notification.VISIBILITY_PUBLIC)
        state = state.copy(currentUrl = "${fixture.baseUrl}/session/next-session")
        fixture.pendingApprovalResponse = null
        onMain { coordinator.onUiStateChanged(state, false) }
        val replacement = fixture.awaitStream(1)
        assertStream(replacement, "next-session")
        assertThat(previous.closed.await(8, TimeUnit.SECONDS)).isTrue()
        eventually("New session clears old approval and honors privacy") {
            val current = notification()
            current != null && approvalActions(current).isEmpty() &&
                current.visibility == Notification.VISIBILITY_PRIVATE &&
                current.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() != "Old session approval"
        }
        replacement.event("activity_summary", """{"summary":"Replacement session remains monitored"}""")
        awaitNotification("Replacement session remains monitored")
        onMain { coordinator.onUiStateChanged(state, false) }
        SystemClock.sleep(500)
        assertThat(fixture.streams).hasSize(2)
        assertThat(notification()?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString())
            .isEqualTo("Replacement session remains monitored")
    }

    @Test
    fun inFlightApprovalFromPreviousSession_cannotOverwriteReplacementNotification() {
        val releasePending = CountDownLatch(1)
        fixture.pendingResponseGate = releasePending
        try {
            onMain { coordinator.onActivityStopped(state, false) }
            fixture.awaitStream(0).event(
                "approval_required",
                """{"approval_id":"approval-123","description":"Previous session approval","choices":["once","deny"]}"""
            )
            awaitNotification("Previous session approval").actions.first().actionIntent.send()
            fixture.awaitRequest("/api/approval/pending")
            state = state.copy(currentUrl = "${fixture.baseUrl}/session/replacement")
            onMain { coordinator.onUiStateChanged(state, false) }
            val replacement = fixture.awaitStream(1)
            replacement.event("activity_summary", """{"summary":"Replacement must retain its notification"}""")
            awaitNotification("Replacement must retain its notification")
            releasePending.countDown()
            assertThat(fixture.pendingResponseSent.await(8, TimeUnit.SECONDS)).isTrue()
            SystemClock.sleep(1_000)
            assertThat(notification()?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString())
                .isEqualTo("Replacement must retain its notification")
            assertThat(fixture.requests.none { it.target == "/api/approval/respond" }).isTrue()
        } finally {
            releasePending.countDown()
        }
    }

    @Test
    fun delayedPreviousSessionPendingIntent_cannotRestoreOldMonitorOrClearNewApproval() {
        onMain { coordinator.onActivityStopped(state, false) }
        fixture.awaitStream(0).event(
            "approval_required",
            """{"approval_id":"approval-123","description":"Old approval action","choices":["once","deny"]}"""
        )
        val oldAction = awaitNotification("Old approval action").actions.first().actionIntent
        state = state.copy(currentUrl = "${fixture.baseUrl}/session/new-session")
        fixture.pendingApprovalResponse = null
        onMain { coordinator.onUiStateChanged(state, false) }
        fixture.awaitStream(1).event(
            "approval_required",
            """{"approval_id":"new-approval","description":"New session approval remains actionable","choices":["once","deny"]}"""
        )
        awaitNotification("New session approval remains actionable")
        oldAction.send()
        SystemClock.sleep(1_000)
        assertThat(notification()?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString())
            .isEqualTo("New session approval remains actionable")
        assertThat(approvalActions(notification()).size).isEqualTo(2)
        assertThat(fixture.requests.none { it.target.startsWith("/api/approval/respond") }).isTrue()
    }

    @Test
    fun delayedPreviousApprovalInSameSession_cannotClearNewApproval() {
        onMain { coordinator.onActivityStopped(state, false) }
        val stream = fixture.awaitStream(0)
        stream.event(
            "approval_required",
            """{"approval_id":"approval-123","description":"Old same-session approval","choices":["once","deny"]}"""
        )
        val oldAction = awaitNotification("Old same-session approval").actions.first().actionIntent
        stream.event(
            "approval_required",
            """{"approval_id":"new-approval","description":"New same-session approval","choices":["once","deny"]}"""
        )
        awaitNotification("New same-session approval")
        oldAction.send()
        SystemClock.sleep(1_000)
        assertThat(notification()?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString())
            .isEqualTo("New same-session approval")
        assertThat(approvalActions(notification()).size).isEqualTo(2)
        assertThat(fixture.requests.none { it.target.startsWith("/api/approval/respond") }).isTrue()
    }

    @Test
    fun inFlightPreviousApprovalInSameSession_cannotOverwriteNewApproval() {
        val releasePending = CountDownLatch(1)
        fixture.pendingResponseGate = releasePending
        try {
            onMain { coordinator.onActivityStopped(state, false) }
            val stream = fixture.awaitStream(0)
            stream.event(
                "approval_required",
                """{"approval_id":"approval-123","description":"Old in-flight approval","choices":["once","deny"]}"""
            )
            awaitNotification("Old in-flight approval").actions.first().actionIntent.send()
            fixture.awaitRequest("/api/approval/pending")
            stream.event(
                "approval_required",
                """{"approval_id":"new-approval","description":"New approval stays actionable","choices":["once","deny"]}"""
            )
            awaitNotification("New approval stays actionable")
            releasePending.countDown()
            assertThat(fixture.pendingResponseSent.await(8, TimeUnit.SECONDS)).isTrue()
            SystemClock.sleep(1_000)
            assertThat(notification()?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString())
                .isEqualTo("New approval stays actionable")
            assertThat(approvalActions(notification()).size).isEqualTo(2)
            assertThat(fixture.requests.none { it.target == "/api/approval/respond" }).isTrue()
        } finally {
            releasePending.countDown()
        }
    }

    private fun assertStream(stream: Stream, sessionId: String, appPrefix: String = "") {
        val encoded = java.net.URLEncoder.encode(sessionId, "UTF-8")
        assertThat(stream.request.target).isEqualTo("$appPrefix/api/session/stream?session_id=$encoded")
        assertThat(stream.request.headers["cookie"]).contains("$cookieName=synthetic-only")
        assertThat(stream.request.headers["accept"]).isEqualTo("text/event-stream")
    }

    private fun notification(): Notification? = notifications.activeNotifications
        .firstOrNull { it.id == NOTIFICATION_ID }?.notification

    private fun approvalActions(notification: Notification?): List<Notification.Action> =
        notification?.actions.orEmpty().filter {
            it.title.toString() != context.getString(R.string.reconnect_notification_action_settings)
        }

    private fun awaitNotification(text: String? = null): Notification {
        try {
            eventually("Notification ${text ?: "posted"}") {
                val current = notification()
                current != null && (text == null ||
                    current.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() == text)
            }
        } catch (error: AssertionError) {
            throw AssertionError(
                "${error.message}; actual=${notification()?.extras?.getCharSequence(Notification.EXTRA_TEXT)}; " +
                    "streams=${fixture.streams.size}, closed=${fixture.streams.map { it.closed.count }}",
                error
            )
        }
        return checkNotNull(notification())
    }

    private fun onMain(action: () -> Unit) = instrumentation.runOnMainSync(action)

    private data class Request(
        val method: String,
        val target: String,
        val headers: Map<String, String>,
        val body: String
    )

    private class Stream(
        val request: Request,
        val socket: Socket,
        private val onEvent: (String, String) -> Unit
    ) {
        val closed = CountDownLatch(1)

        fun event(name: String, json: String) {
            onEvent(name, json)
            synchronized(socket) {
                socket.getOutputStream().apply {
                    write("event: $name\ndata: $json\n\n".toByteArray())
                    flush()
                }
            }
        }
    }

    private class SessionServer : AutoCloseable {
        private val listener = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val baseUrl = "http://127.0.0.1:${listener.localPort}"
        val requests = CopyOnWriteArrayList<Request>()
        val streams = CopyOnWriteArrayList<Stream>()
        @Volatile
        var pendingResponseGate: CountDownLatch? = null
        @Volatile
        var pendingApprovalPollEnabled = false
        @Volatile
        var pendingApprovalResponse: String? = null
        val pendingResponseSent = CountDownLatch(1)
        private val sockets = CopyOnWriteArrayList<Socket>()
        private val workers = CopyOnWriteArrayList<Thread>()
        private val acceptor = thread(name = "issue123-http", isDaemon = true) {
            while (!listener.isClosed) {
                val socket = try {
                    listener.accept()
                } catch (_: SocketException) {
                    break
                }
                sockets += socket
                workers += thread(name = "issue123-http-client", isDaemon = true) {
                    handle(socket)
                }
            }
        }

        fun awaitStream(index: Int): Stream {
            eventually("Authenticated SSE connection $index") { streams.size > index }
            return streams[index]
        }

        fun awaitRequest(path: String): Request {
            eventually("HTTP request $path") { requests.any { it.target.substringBefore('?') == path } }
            return requests.first { it.target.substringBefore('?') == path }
        }

        private fun handle(socket: Socket) {
            var stream: Stream? = null
            try {
                socket.use {
                    socket.soTimeout = 15_000
                    val reader = socket.getInputStream().bufferedReader()
                    val first = checkNotNull(reader.readLine()).split(' ')
                    val headers = mutableMapOf<String, String>()
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        headers[line.substringBefore(':').lowercase()] = line.substringAfter(':').trim()
                    }
                    val chars = CharArray(headers["content-length"]?.toInt() ?: 0)
                    var offset = 0
                    while (offset < chars.size) {
                        val count = reader.read(chars, offset, chars.size - offset)
                        check(count > 0)
                        offset += count
                    }
                    val request = Request(first[0], first[1], headers, String(chars))
                    requests += request
                    val output = socket.getOutputStream()
                    if (request.target.removePrefix("/mounted/hermes").startsWith("/api/session/stream?")) {
                        output.write(
                            ("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\n" +
                                "Connection: close\r\n\r\n: fixture ready\n\n").toByteArray()
                        )
                        output.flush()
                        stream = Stream(request, socket) { name, json ->
                            if (name == "approval_required") {
                                val payload = runCatching { JSONObject(json) }.getOrNull()
                                val approvalId = payload?.optString("approval_id")?.trim()
                                val description = payload?.optString("description")?.trim()
                                    ?: payload?.optString("summary")?.trim()
                                    ?: "Hermes needs your approval to continue."
                                val choices = payload?.optJSONArray("choices")
                                val choicesJson = if (choices != null) choices.toString() else """["once","session","always","deny"]"""
                                pendingApprovalResponse = if (!approvalId.isNullOrBlank()) {
                                    """{"pending":{"approval_id":"$approvalId","session_id":"regression-123","description":"$description","choices":$choicesJson},"pending_count":1}"""
                                } else {
                                    null
                                }
                            } else if (name == "activity_summary" || name == "process_complete" ||
                                name == "turn_completed" || name == "turn_failed" || name == "bg_task_complete"
                            ) {
                                pendingApprovalResponse = null
                            }
                        }
                        streams += checkNotNull(stream)
                        // Observe peer closure, rather than treating notification removal as socket proof.
                        socket.soTimeout = 0
                        while (reader.read() != -1) { /* Wait for client EOF. */ }
                    } else {
                        if (request.target.startsWith("/api/approval/pending?")) {
                            check(pendingResponseGate?.await(8, TimeUnit.SECONDS) != false)
                        }
                        val body = (
                            if (request.target.startsWith("/api/approval/pending?") &&
                                !pendingApprovalResponse.isNullOrBlank()
                            ) {
                                pendingApprovalResponse!!
                            } else if (request.target.startsWith("/api/approval/pending?")) {
                                """{"pending":null,"pending_count":0}"""
                            } else {
                                """{"ok":true}"""
                            }
                        ).toByteArray()
                        output.write(
                            ("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n" +
                                "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n").toByteArray()
                        )
                        output.write(body)
                        output.flush()
                        if (request.target.startsWith("/api/approval/pending?")) {
                            pendingResponseSent.countDown()
                        }
                    }
                }
            } catch (_: SocketException) {
                // Service cancellation and fixture EOF intentionally close sockets.
            } finally {
                stream?.closed?.countDown()
                sockets.remove(socket)
            }
        }

        override fun close() {
            listener.close()
            sockets.forEach { runCatching { it.close() } }
            acceptor.join(2_000)
            workers.forEach { it.join(2_000) }
        }
    }

    companion object {
        private const val CHANNEL_ID = "hermes_webui_notifications"
        private const val NOTIFICATION_ID = 20_001

        private fun eventually(description: String, predicate: () -> Boolean) {
            // Android can defer the first FGS notification for ten seconds.
            val deadline = SystemClock.uptimeMillis() + 15_000
            while (SystemClock.uptimeMillis() < deadline) {
                if (predicate()) return
                SystemClock.sleep(50)
            }
            throw AssertionError("Timed out: $description")
        }
    }
}
