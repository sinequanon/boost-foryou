package android.content;
import java.util.Set;
public interface SharedPreferences {
    boolean getBoolean(String key, boolean defValue);
    Set<String> getStringSet(String key, Set<String> defValues);
    String getString(String key, String defValue);
    Editor edit();
    interface Editor {
        Editor putString(String key, String value);
        void apply();
    }
}
