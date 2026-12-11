package android.text;
public class SpannableStringBuilder implements Spanned {
    private final StringBuilder value = new StringBuilder();
    public SpannableStringBuilder append(CharSequence s) { value.append(s); return this; }
    public SpannableStringBuilder append(char c) { value.append(c); return this; }
    public void setSpan(Object what, int start, int end, int flags) { }
    public int length() { return value.length(); }
    public char charAt(int i) { return value.charAt(i); }
    public CharSequence subSequence(int s, int e) { return value.subSequence(s, e); }
    public String toString() { return value.toString(); }
}
