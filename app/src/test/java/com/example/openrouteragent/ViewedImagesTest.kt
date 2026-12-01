package com.example.openrouteragent

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ViewedImagesTest {
    private val ref = "a".repeat(64) + ".jpg"
    @Test fun attachesOnlyAfterCompleteToolGroup() {
        val body = """{"input":[{"type":"function_call","name":"view_image","call_id":"a"},{"type":"function_call","name":"other","call_id":"b"},{"type":"function_call_output","call_id":"a","output":"{\"ok\":true,\"imageRef\":\"$ref\"}"}]}"""
        assertEquals(body, attachViewedImages(body) { "data:image/jpeg;base64,AA==" })
        val full = JSONObject(body)
        full.getJSONArray("input").put(JSONObject().put("type","function_call_output").put("call_id","b").put("output","ok"))
        val enriched = JSONObject(attachViewedImages(full.toString()) { "data:image/jpeg;base64,AA==" })
        val input = enriched.getJSONArray("input")
        assertEquals(5, input.length())
        assertEquals("b", input.getJSONObject(3).getString("call_id"))
        assertEquals("input_image", input.getJSONObject(4).getJSONArray("content").getJSONObject(1).getString("type"))
    }
}
