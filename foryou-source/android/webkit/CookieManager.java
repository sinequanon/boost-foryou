package android.webkit;
public class CookieManager {
    public static CookieManager getInstance() { throw new RuntimeException("stub"); }
    public String getCookie(String url) { throw new RuntimeException("stub"); }
    public void removeAllCookies(android.webkit.ValueCallback<Boolean> callback) {}
    @SuppressWarnings("deprecation")
    public void removeAllCookie() {}
    public void setCookie(String url, String value) {}
    public void flush() {}
}
