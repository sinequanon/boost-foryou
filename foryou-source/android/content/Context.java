package android.content;
public abstract class Context {
    public static final int MODE_PRIVATE = 0;
    public abstract String getPackageName();
    public abstract SharedPreferences getSharedPreferences(String name, int mode);
    public void startActivity(Intent intent) {}
}
