package android.content;
public final class Intent {
    public static final int FLAG_ACTIVITY_NEW_TASK = 0x10000000;
    public Intent(Context packageContext, Class<?> cls) {}
    public Intent putExtra(String name, String value) { return this; }
    public Intent addFlags(int flags) { return this; }
}
