package com.moteagent.mote.network.protocol

import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class ProtocolModelsTest {
    @Test
    fun userMessageMatchesBackendFieldNames() {
        val raw = MoteProtocol.encode(
            MessageTypes.USER_MESSAGE,
            UserMessageData("你好", "voice", "local-1", conversationId = "conv-1"),
            UserMessageData.serializer(),
            id = "c-test",
        )
        val frame = MoteProtocol.json.parseToJsonElement(raw).jsonObject
        assertEquals(1L, frame.getValue("v").jsonPrimitive.long)
        assertEquals("user_message", frame.getValue("type").jsonPrimitive.content)
        assertEquals("c-test", frame.getValue("id").jsonPrimitive.content)
        val data = frame.getValue("data").jsonObject
        assertEquals("voice", data.getValue("input_mode").jsonPrimitive.content)
        assertEquals("local-1", data.getValue("client_msg_id").jsonPrimitive.content)
        assertEquals("conv-1", data.getValue("conversation_id").jsonPrimitive.content)
        assertFalse(data.containsKey("foreground_app"))
    }

    @Test
    fun replyWithoutConversationFallsBackToDefault() {
        val raw = """
            {
              "v": 1, "type": "agent_reply", "id": "s-1", "seq": 3,
              "data": {"message_id": "msg-1", "text": "好的", "mode": "fast"}
            }
        """.trimIndent()
        val reply = MoteProtocol.decodeData<AgentReplyData>(MoteProtocol.decodeEnvelope(raw))
        assertEquals("default", reply.conversationId)
    }

    @Test
    fun cancelAndHeartbeatUseTransientEnvelopeWithoutSeq() {
        val cancel = MoteProtocol.json.parseToJsonElement(
            MoteProtocol.encode(MessageTypes.CANCEL, CancelData(), CancelData.serializer()),
        ).jsonObject
        assertFalse(cancel.containsKey("seq"))
        assertEquals("user_stop", cancel.getValue("data").jsonObject.getValue("reason").jsonPrimitive.content)

        val pong = MoteProtocol.json.parseToJsonElement(
            MoteProtocol.encode(MessageTypes.PONG, PongData(123), PongData.serializer()),
        ).jsonObject
        assertFalse(pong.containsKey("seq"))
        assertEquals(123L, pong.getValue("data").jsonObject.getValue("echo").jsonPrimitive.long)
    }

    @Test
    fun decodesEveryActionIncludingFutureUnsupportedType() {
        val raw = """
            {
              "v": 1, "type": "action", "id": "s-1", "ts": "2026-12-03T00:00:00.000Z",
              "seq": 7,
              "data": {
                "action_id": "act-1", "timeout_ms": 15000, "reason": "test",
                "action": {"type": "future_action", "new_field": true}
              }
            }
        """.trimIndent()
        val envelope = MoteProtocol.decodeEnvelope(raw)
        val action = MoteProtocol.decodeData<ActionRequestData>(envelope)
        assertEquals(7L, envelope.seq)
        assertEquals("future_action", action.action.type)
        assertEquals(300, action.action.durationMs)
    }

    @Test
    fun decodesApprovalTimeoutAndTurnIdentity() {
        val raw = """
            {
              "v": 1, "type": "approval_request", "id": "s-2", "seq": 9,
              "data": {
                "request_id": "apr-1", "turn_id": "turn-1", "risk_level": "high",
                "title": "确认发送", "reason": "敏感操作",
                "action": {"type": "tap", "x": 1, "y": 2},
                "expires_at": "2026-12-03T14:02:04Z", "timeout_s": 60,
                "summary": "发送消息"
              }
            }
        """.trimIndent()
        val request = MoteProtocol.decodeData<ApprovalRequestData>(MoteProtocol.decodeEnvelope(raw))
        assertEquals("apr-1", request.requestId)
        assertEquals("turn-1", request.turnId)
        assertEquals(60, request.timeoutSeconds)
        assertEquals("发送消息", request.summary)
    }

    @Test
    fun optionalActionResultFieldsAreOmitted() {
        val raw = MoteProtocol.encode(
            MessageTypes.ACTION_RESULT,
            ActionResultData("act-1", "unsupported"),
            ActionResultData.serializer(),
        )
        val data = MoteProtocol.json.parseToJsonElement(raw).jsonObject.getValue("data").jsonObject
        assertEquals("unsupported", data.getValue("status").jsonPrimitive.content)
        assertFalse(data.containsKey("error"))
        assertFalse(data.containsKey("ui_tree"))
        assertEquals("false", data.getValue("screen_changed").jsonPrimitive.content)
    }
}
