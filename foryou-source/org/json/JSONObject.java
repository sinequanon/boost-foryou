package org.json;
public class JSONObject {
    public static final Object NULL = new Object();
    public JSONObject() {}
    public JSONObject(String json) throws JSONException { throw new RuntimeException("stub"); }
    public JSONObject put(String name, Object value) throws JSONException { throw new RuntimeException("stub"); }
    public JSONObject put(String name, boolean value) throws JSONException { throw new RuntimeException("stub"); }
    public JSONObject put(String name, int value) throws JSONException { throw new RuntimeException("stub"); }
    public String optString(String name) { throw new RuntimeException("stub"); }
    public JSONObject optJSONObject(String name) { throw new RuntimeException("stub"); }
    public JSONArray optJSONArray(String name) { throw new RuntimeException("stub"); }
    public String optString(String name, String fallback) { throw new RuntimeException("stub"); }
    public boolean optBoolean(String name, boolean fallback) { throw new RuntimeException("stub"); }
}
