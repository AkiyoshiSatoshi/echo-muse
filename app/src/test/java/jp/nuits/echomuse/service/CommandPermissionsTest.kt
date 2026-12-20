package jp.nuits.echomuse.service

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CommandPermissionsTest {
    private val flow = CommandPermissions()

    @Test fun preservesFirstCommandAndTakesItOnlyOnce() {
        var opened = 0
        flow.openSettings = { opened++; true }
        val args = JSONObject().put("percent", 42)
        val result = flow.request("display.set_brightness", args, "owner", 100)
        assertFalse(result.getBoolean("ok"))
        assertTrue(result.getString("error").startsWith("permission_required: Modify system settings"))
        args.put("percent", 80)
        val duplicate = flow.request("media.next", JSONObject(), "owner", 101)
        assertTrue(duplicate.getString("error").startsWith("permission_pending"))
        assertEquals(1, opened)
        val message = flow.takeOnReturn()!!.retry(102) { name, params, owner ->
            assertEquals("owner", owner)
            assertEquals("display.set_brightness", name)
            assertEquals(42, params.getInt("percent"))
            JSONObject().put("ok", true).put("payload", JSONObject())
        }
        assertTrue(message.contains("42%"))
        assertNull(flow.takeOnReturn())
    }

    @Test fun expiredCommandDoesNotBlockOrExecute() {
        flow.openSettings = { true }
        flow.request("media.next", JSONObject(), "owner", 20)
        assertTrue(flow.isPending("media.next", "owner", 120_019))
        assertFalse(flow.isPending("media.next", "owner", 120_020))
        assertFalse(flow.isPending("media.next", "newOwner", 21))
        val message = flow.takeOnReturn()!!.retry(120_020) { _, _, _ -> error("must not execute") }
        assertTrue(message.contains("時間"))
    }

    @Test fun failedOrBackgroundLaunchDoesNotQueue() {
        assertFalse(flow.request("media.pause", JSONObject(), "owner", 0).getBoolean("ok"))
        assertNull(flow.takeOnReturn())
        flow.openSettings = { false }
        assertFalse(flow.request("media.pause", JSONObject(), "owner", 1).getBoolean("ok"))
        assertNull(flow.takeOnReturn())
    }

    @Test fun deniedOrFailedRetryDoesNotReopenSettings() {
        var opened = 0
        flow.openSettings = { opened++; true }
        val result = flow.request("media.pause", JSONObject(), "owner", 0)
        assertTrue(result.getString("error").contains("Notification access"))
        val denied = flow.takeOnReturn()!!.retry(1) { _, _, _ -> CommandPermissions.missingAccess() }
        assertTrue(denied.contains("許可されなかった"))
        assertNull(flow.takeOnReturn())
        flow.request("media.pause", JSONObject(), "owner", 2)
        val failed = flow.takeOnReturn()!!.retry(3) { _, _, _ -> throw SecurityException() }
        assertTrue(failed.contains("操作できませんでした"))
        assertEquals(2, opened)
    }
}
