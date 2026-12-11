package dev.mcloader.compat.aw;

/** AW 文件格式错误。带上行号，否则用户面对一个 200 行的文件无从下手。 */
public final class AccessWidenerFormatException extends RuntimeException {
    private final String source;
    private final int line;

    public AccessWidenerFormatException(String source, int line, String message) {
        super(source + ":" + line + ": " + message);
        this.source = source;
        this.line = line;
    }

    public String source() {
        return source;
    }

    public int line() {
        return line;
    }
}
