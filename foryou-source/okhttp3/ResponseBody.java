package okhttp3;
import java.io.IOException;
public abstract class ResponseBody {
    public String string() throws IOException { throw new RuntimeException("stub"); }
    public static ResponseBody create(MediaType contentType, String content) { throw new RuntimeException("stub"); }
}
