import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Random;
import java.util.Vector;
import javax.microedition.io.Connector;
import javax.microedition.io.StreamConnection;

/**
 * A connection to a server for MIDletPascal: {@code uses Net;}.
 *
 * <p>One connection that stays open, for a chat or a game that talks to its server, rather than
 * the request and response of the built-in HTTP functions. Text goes both ways in UTF-8, as lines
 * over TCP ({@code socket://}, or {@code ssl://} encrypted) or as the messages of a WebSocket
 * ({@code ws://}, or {@code wss://} encrypted), which is what gets through proxies and hosts that
 * only pass HTTP. Connecting, reading and writing all happen on threads of their own, so no
 * function here ever waits on the network: a game loop polls {@code net_status} and
 * {@code net_lines} and keeps drawing in the meantime.
 *
 * <p>The compiler copies only {@code Lib_net.class} into the jar, so there can be no inner or
 * helper classes: an instance of this class is one connection, and both of its threads run it.
 * Only {@code public static} methods with int and String arguments are visible to the compiler,
 * so everything else here is package-private, and synchronization is done with blocks, since a
 * {@code public static synchronized} method would vanish from the library.
 */
class Lib_net implements Runnable {

    static final int FAILED = -1;
    static final int CLOSED = 0;
    static final int CONNECTING = 1;
    static final int CONNECTED = 2;

    // a line longer than this is handed over in pieces rather than growing without end
    static final int MAX_LINE = 65536;

    // the longest line of a websocket handshake that is still taken for one
    static final int MAX_HEADER = 8192;

    // websocket frame types
    static final int CONTINUATION = 0;
    static final int TEXT = 1;
    static final int BINARY = 2;
    static final int CLOSE = 8;
    static final int PING = 9;
    static final int PONG = 10;

    // a websocket that sent nothing for this many milliseconds sends a ping: proxies drop a
    // silent connection, cloudflare after 100 seconds
    static final int PING_INTERVAL = 30000;

    static final Random random = new Random();

    // the connection of the last net_open, null before the first; one that was replaced or
    // closed keeps running only until its threads notice
    static Lib_net current;

    // what Connector opens: socket://host:port or ssl://host:port
    final String address;

    // the Host header and the path of a websocket, both null for plain lines
    final String host;
    final String path;

    // everything below is guarded by the instance
    int status = CONNECTING;
    String error = "";
    boolean closed = false;

    // the server asked to close its websocket: whatever fails from here on is no failure
    boolean closing = false;
    int threads = 0;
    StreamConnection connection;
    InputStream input;
    OutputStream output;

    // received lines not read yet, as Strings, and what waits to be sent, as byte arrays
    final Vector incoming = new Vector();
    final Vector outgoing = new Vector();

    // the line or message being received, and the bytes read but not looked at yet; only the
    // reading thread touches these
    byte[] line = new byte[256];
    int length = 0;
    final byte[] chunk = new byte[1024];
    int chunkPosition = 0;
    int chunkLength = 0;

    Lib_net(String address, String host, String path) {
        this.address = address;
        this.host = host;
        this.path = path;
    }

    /**
     * Starts connecting to {@code address}, closing the connection opened before. The address is
     * {@code host:port} or {@code socket://host:port} for lines over TCP,
     * {@code ssl://host:port} for the same encrypted, or {@code ws://host/path} and
     * {@code wss://host/path} for a WebSocket, where the port may be given and is otherwise 80
     * and 443. Returns 1 when the address is well formed and the attempt has started, otherwise
     * 0; whether it succeeds shows in {@code net_status}.
     */
    public static int net_open(String address) {
        net_close();

        Lib_net connection = parse(address);

        if (connection == null) {
            return 0;
        }

        current = connection;
        new Thread(connection).start();
        return 1;
    }

    /**
     * The state of the connection: 1 while connecting, 2 when connected, 0 when closed (never
     * opened, closed by {@code net_close}, or closed by the server), -1 when connecting or the
     * connection itself failed; {@code net_error} then says why.
     */
    public static int net_status() {
        Lib_net connection = current;

        if (connection == null) {
            return CLOSED;
        }

        synchronized (connection) {
            return connection.status;
        }
    }

    /**
     * Sends {@code text} followed by a line break, or as one message, without a line break, over
     * a WebSocket. It is queued and sent in the background, so
     * it may be called while still connecting: it goes out as soon as the connection is up.
     * Returns 1 when queued, 0 when there is no connection to send it on.
     */
    public static int net_send(String text) {
        return queue(text, true);
    }

    /**
     * Sends {@code text} exactly as it is, without a line break, for a protocol that wants
     * {@code chr(13) + chr(10)} or a prompt answered on the same line. Over a WebSocket it is
     * the same as {@code net_send}. Returns as {@code net_send} does.
     */
    public static int net_write(String text) {
        return queue(text, false);
    }

    /** The number of received lines, or WebSocket messages, waiting to be read. */
    public static int net_lines() {
        Lib_net connection = current;

        if (connection == null) {
            return 0;
        }

        synchronized (connection) {
            return connection.incoming.size();
        }
    }

    /**
     * The next received line or message without its line break, or an empty string when none is waiting;
     * {@code net_lines} tells an empty line from no line. Lines that arrived before the
     * connection closed can still be read afterward, until the next {@code net_open}.
     */
    public static String net_read() {
        Lib_net connection = current;

        if (connection == null) {
            return "";
        }

        synchronized (connection) {
            if (connection.incoming.isEmpty()) {
                return "";
            }

            String line = (String) connection.incoming.elementAt(0);
            connection.incoming.removeElementAt(0);
            return line;
        }
    }

    /** Why the connection failed, as the runtime put it, or an empty string. */
    public static String net_error() {
        Lib_net connection = current;

        if (connection == null) {
            return "";
        }

        synchronized (connection) {
            return connection.error;
        }
    }

    /**
     * Closes the connection; text still queued is dropped. Received lines stay readable.
     * Nothing happens when there is no connection.
     */
    public static void net_close() {
        Lib_net connection = current;

        if (connection != null) {
            connection.finish(CLOSED, null);
        }
    }

    static int queue(String text, boolean lineBreak) {
        Lib_net connection = current;

        if (connection == null) {
            return 0;
        }

        byte[] bytes;

        if (connection.path != null) {
            bytes = frame(TEXT, encode(text));
        } else {
            bytes = encode(lineBreak ? text + "\n" : text);
        }

        synchronized (connection) {
            if (connection.closed) {
                return 0;
            }

            connection.outgoing.addElement(bytes);
            connection.notifyAll();
            return 1;
        }
    }

    // a connection for the address, not opened yet, or null when the address is not well formed.
    // a socket:// or ssl:// without a host would be a server socket and is refused too, a client
    // is all this is
    static Lib_net parse(String address) {
        if (address == null) {
            return null;
        }

        String rest = address.trim();

        // the address of a websocket goes into an http request, where a space or a line break
        // from, say, the name of a player would end the path and could add a header
        for (int i = 0; i < rest.length(); i++) {
            if (rest.charAt(i) <= ' ' || rest.charAt(i) == 0x7F) {
                return null;
            }
        }

        String scheme = "socket";
        int separator = rest.indexOf("://");

        if (separator >= 0) {
            scheme = rest.substring(0, separator).toLowerCase();
            rest = rest.substring(separator + 3);
        }

        boolean webSocket = scheme.equals("ws") || scheme.equals("wss");
        boolean secure = scheme.equals("ssl") || scheme.equals("wss");

        if (!webSocket && !secure && !scheme.equals("socket")) {
            return null;
        }

        String path = null;

        if (webSocket) {
            int end = 0;

            while (end < rest.length() && rest.charAt(end) != '/' && rest.charAt(end) != '?') {
                end++;
            }

            path = rest.substring(end);
            rest = rest.substring(0, end);

            if (!path.startsWith("/")) {
                path = "/" + path;
            }
        }

        String host = rest;
        int colon = rest.lastIndexOf(':');

        if (webSocket && colon < 0) {
            rest = rest + (secure ? ":443" : ":80");
            colon = rest.lastIndexOf(':');
        }

        if (colon <= 0 || colon == rest.length() - 1) {
            return null;
        }

        try {
            int port = Integer.parseInt(rest.substring(colon + 1));

            if (port < 1 || port > 65535) {
                return null;
            }
        } catch (NumberFormatException e) {
            return null;
        }

        return new Lib_net((secure ? "ssl://" : "socket://") + rest, host, path);
    }

    // the first thread to run connects and then reads; it starts the second, which writes
    public void run() {
        boolean writer;

        synchronized (this) {
            writer = threads++ > 0;
        }

        if (writer) {
            writeLoop();
        } else {
            connectAndRead();
        }
    }

    void connectAndRead() {
        try {
            StreamConnection opened = (StreamConnection) Connector.open(address, Connector.READ_WRITE);

            synchronized (this) {
                connection = opened;

                if (!closed) {
                    input = opened.openInputStream();
                    output = opened.openOutputStream();
                }

                if (closed) {
                    // net_close came while connecting, and could not close what did not exist yet
                    closeStreams();
                    return;
                }
            }

            if (path != null) {
                shakeHands();
            }

            synchronized (this) {
                if (closed) {
                    return;
                }

                status = CONNECTED;
            }

            new Thread(this).start();

            if (path != null) {
                readMessages();
            } else {
                readLines();
            }
        } catch (Throwable e) {
            finish(FAILED, e);
        }
    }

    void readLines() throws IOException {
        int b = read();

        while (b >= 0) {
            if (b == '\n') {
                deliver();
            } else {
                append((byte) b);
            }

            b = read();
        }

        // the server closed the connection; a last line without a line break still counts
        if (length > 0) {
            deliver();
        }

        finish(CLOSED, null);
    }

    // the http request that turns the connection into a websocket (rfc 6455)
    void shakeHands() throws IOException {
        byte[] nonce = new byte[16];

        for (int i = 0; i < nonce.length; i++) {
            nonce[i] = (byte) random.nextInt();
        }

        String key = base64(nonce);

        // cloudflare turns away a request that names no user agent
        output.write(encode("GET " + path + " HTTP/1.1\r\n"
            + "Host: " + host + "\r\n"
            + "Upgrade: websocket\r\n"
            + "Connection: Upgrade\r\n"
            + "Sec-WebSocket-Key: " + key + "\r\n"
            + "Sec-WebSocket-Version: 13\r\n"
            + "User-Agent: Mozilla/5.0 (compatible; Lib_net)\r\n"
            + "\r\n"));
        output.flush();

        String answer = readHeader();

        if (!answer.startsWith("HTTP/1.1 101")) {
            throw new IOException("no websocket there: " + answer);
        }

        String accept = "";
        String header = readHeader();

        while (header.length() > 0) {
            int colon = header.indexOf(':');

            if (colon > 0 && header.substring(0, colon).toLowerCase().equals("sec-websocket-accept")) {
                accept = header.substring(colon + 1).trim();
            }

            header = readHeader();
        }

        if (!accept.equals(base64(sha1(encode(key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"))))) {
            throw new IOException("wrong websocket handshake");
        }
    }

    String readHeader() throws IOException {
        byte[] bytes = new byte[MAX_HEADER];
        int n = 0;
        int b = need();

        while (b != '\n') {
            if (n == MAX_HEADER) {
                throw new IOException("websocket handshake too long");
            }

            bytes[n++] = (byte) b;
            b = need();
        }

        return decode(bytes, n).trim();
    }

    void readMessages() throws IOException {
        // true between the first and the last frame of a message sent in several
        boolean unfinished = false;

        while (true) {
            int first = read();

            if (first < 0) {
                finish(CLOSED, null);
                return;
            }

            int second = need();
            int type = first & 0x0F;
            boolean last = (first & 0x80) != 0;
            int size = second & 0x7F;

            // the reserved bits belong to extensions, and none was asked for; a server never masks
            if ((first & 0x70) != 0 || (second & 0x80) != 0) {
                throw new IOException("wrong websocket frame");
            }

            if (type >= CLOSE) {
                if (!last || size > 125) {
                    throw new IOException("wrong websocket frame");
                }

                byte[] payload = new byte[size];

                for (int i = 0; i < size; i++) {
                    payload[i] = (byte) need();
                }

                if (type == CLOSE) {
                    synchronized (this) {
                        closing = true;
                    }

                    answerFirst(frame(CLOSE, payload));
                    return;
                }

                if (type == PING) {
                    answerFirst(frame(PONG, payload));
                }

                continue;
            }

            // a server may send text as binary, node's does when it passes on what it received
            if (type > BINARY || (type == CONTINUATION) != unfinished) {
                throw new IOException("wrong websocket frame");
            }

            if (size == 126) {
                size = (need() << 8) | need();
            } else if (size == 127) {
                for (int i = 0; i < 4; i++) {
                    if (need() != 0) {
                        throw new IOException("websocket message too long");
                    }
                }

                size = (need() << 24) | (need() << 16) | (need() << 8) | need();

                if (size < 0) {
                    throw new IOException("websocket message too long");
                }
            }

            for (int i = 0; i < size; i++) {
                append((byte) need());
            }

            unfinished = !last;

            if (last) {
                if (length > 0 && line[length - 1] == '\n') {
                    length--;
                }

                deliver();
            }
        }
    }

    // a pong or the answer to a close goes ahead of the text waiting to be sent
    void answerFirst(byte[] frame) {
        synchronized (this) {
            if (!closed) {
                outgoing.insertElementAt(frame, 0);
                notifyAll();
            }
        }
    }

    // the next byte, or -1 when the server closed the connection
    int read() throws IOException {
        if (chunkPosition == chunkLength) {
            chunkPosition = 0;
            chunkLength = 0;

            int count = input.read(chunk);

            if (count < 0) {
                return -1;
            }

            chunkLength = count;

            if (count == 0) {
                return read();
            }
        }

        return chunk[chunkPosition++] & 0xFF;
    }

    // the next byte where the connection must not end
    int need() throws IOException {
        int b = read();

        if (b < 0) {
            throw new IOException("the server closed the connection");
        }

        return b;
    }

    void append(byte b) {
        if (length == line.length) {
            if (length == MAX_LINE) {
                deliver();
            } else {
                byte[] grown = new byte[length * 2];
                System.arraycopy(line, 0, grown, 0, length);
                line = grown;
            }
        }

        line[length++] = b;
    }

    void writeLoop() {
        try {
            while (true) {
                byte[] bytes = null;

                synchronized (this) {
                    while (bytes == null) {
                        if (closed) {
                            return;
                        }

                        if (!outgoing.isEmpty()) {
                            bytes = (byte[]) outgoing.elementAt(0);
                            outgoing.removeElementAt(0);
                        } else if (path == null) {
                            wait();
                        } else {
                            wait(PING_INTERVAL);

                            if (outgoing.isEmpty() && !closed) {
                                bytes = frame(PING, new byte[0]);
                            }
                        }
                    }
                }

                output.write(bytes);
                output.flush();

                if (path != null && (bytes[0] & 0x0F) == CLOSE) {
                    // the server asked to close, and now has its answer
                    finish(CLOSED, null);
                    return;
                }
            }
        } catch (Throwable e) {
            finish(FAILED, e);
        }
    }

    // one whole websocket frame; what a client sends is always masked
    static byte[] frame(int type, byte[] payload) {
        int size = payload.length;
        int head = size < 126 ? 2 : size < 65536 ? 4 : 10;
        byte[] bytes = new byte[head + 4 + size];
        bytes[0] = (byte) (0x80 | type);

        if (size < 126) {
            bytes[1] = (byte) (0x80 | size);
        } else {
            bytes[1] = (byte) (0x80 | (size < 65536 ? 126 : 127));

            // the size fills the end of the head; an array is never long enough for the rest
            for (int i = head - 1, left = size; i > 1; i--, left >>>= 8) {
                bytes[i] = (byte) left;
            }
        }

        int mask = random.nextInt();

        for (int i = 0; i < 4; i++) {
            bytes[head + i] = (byte) (mask >>> (8 * i));
        }

        for (int i = 0; i < size; i++) {
            bytes[head + 4 + i] = (byte) (payload[i] ^ bytes[head + (i & 3)]);
        }

        return bytes;
    }

    static String base64(byte[] bytes) {
        String digits = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
        StringBuffer text = new StringBuffer();

        for (int i = 0; i < bytes.length; i += 3) {
            int left = bytes.length - i;
            int group = (bytes[i] & 0xFF) << 16
                | (left > 1 ? (bytes[i + 1] & 0xFF) << 8 : 0)
                | (left > 2 ? bytes[i + 2] & 0xFF : 0);

            text.append(digits.charAt(group >> 18));
            text.append(digits.charAt((group >> 12) & 0x3F));
            text.append(left > 1 ? digits.charAt((group >> 6) & 0x3F) : '=');
            text.append(left > 2 ? digits.charAt(group & 0x3F) : '=');
        }

        return text.toString();
    }

    // cldc has no MessageDigest, and the handshake is checked with a sha-1
    static byte[] sha1(byte[] message) {
        int blocks = (message.length + 8) / 64 + 1;
        byte[] data = new byte[blocks * 64];
        System.arraycopy(message, 0, data, 0, message.length);
        data[message.length] = (byte) 0x80;

        for (int i = 0, bits = message.length * 8; i < 4; i++, bits >>>= 8) {
            data[data.length - 1 - i] = (byte) bits;
        }

        int[] h = {0x67452301, 0xEFCDAB89, 0x98BADCFE, 0x10325476, 0xC3D2E1F0};
        int[] w = new int[80];

        for (int block = 0; block < blocks; block++) {
            for (int i = 0; i < 80; i++) {
                if (i < 16) {
                    int at = block * 64 + i * 4;
                    w[i] = (data[at] & 0xFF) << 24 | (data[at + 1] & 0xFF) << 16
                        | (data[at + 2] & 0xFF) << 8 | data[at + 3] & 0xFF;
                } else {
                    w[i] = rotate(w[i - 3] ^ w[i - 8] ^ w[i - 14] ^ w[i - 16], 1);
                }
            }

            int a = h[0], b = h[1], c = h[2], d = h[3], e = h[4];

            for (int i = 0; i < 80; i++) {
                int f;

                if (i < 20) {
                    f = ((b & c) | (~b & d)) + 0x5A827999;
                } else if (i < 40) {
                    f = (b ^ c ^ d) + 0x6ED9EBA1;
                } else if (i < 60) {
                    f = ((b & c) | (b & d) | (c & d)) + 0x8F1BBCDC;
                } else {
                    f = (b ^ c ^ d) + 0xCA62C1D6;
                }

                int next = rotate(a, 5) + f + e + w[i];
                e = d;
                d = c;
                c = rotate(b, 30);
                b = a;
                a = next;
            }

            h[0] += a;
            h[1] += b;
            h[2] += c;
            h[3] += d;
            h[4] += e;
        }

        byte[] digest = new byte[20];

        for (int i = 0; i < 20; i++) {
            digest[i] = (byte) (h[i / 4] >>> (24 - 8 * (i % 4)));
        }

        return digest;
    }

    static int rotate(int value, int bits) {
        return (value << bits) | (value >>> (32 - bits));
    }

    void deliver() {
        // a line break sent as "\r\n" leaves its "\r" behind
        int end = length > 0 && line[length - 1] == '\r' ? length - 1 : length;
        String text = decode(line, end);
        length = 0;

        synchronized (this) {
            if (!closed) {
                incoming.addElement(text);
            }
        }
    }

    // ends the connection once: the first reason wins, so net_close is not later reported as a
    // failure by a thread whose read the closing interrupted
    void finish(int reason, Throwable cause) {
        synchronized (this) {
            if (closed) {
                return;
            }

            closed = true;
            status = closing ? CLOSED : reason;

            if (cause != null && !closing) {
                String message = cause.getMessage();
                error = message != null && message.length() > 0 ? message : cause.toString();
            }

            outgoing.removeAllElements();
            notifyAll();
            closeStreams();
        }
    }

    void closeStreams() {
        try {
            if (input != null) {
                input.close();
            }
        } catch (IOException e) {
        }

        try {
            if (output != null) {
                output.close();
            }
        } catch (IOException e) {
        }

        try {
            if (connection != null) {
                connection.close();
            }
        } catch (IOException e) {
        }
    }

    // utf-8 by hand: cldc 1.0 only promises the platform's default encoding to String.getBytes
    static byte[] encode(String text) {
        int length = text.length();
        byte[] bytes = new byte[length * 4];
        int n = 0;

        for (int i = 0; i < length; i++) {
            int c = text.charAt(i);

            if (c >= 0xD800 && c <= 0xDBFF && i + 1 < length) {
                int low = text.charAt(i + 1);

                if (low >= 0xDC00 && low <= 0xDFFF) {
                    c = 0x10000 + ((c - 0xD800) << 10) + (low - 0xDC00);
                    i++;
                }
            }

            if (c < 0x80) {
                bytes[n++] = (byte) c;
            } else if (c < 0x800) {
                bytes[n++] = (byte) (0xC0 | (c >> 6));
                bytes[n++] = (byte) (0x80 | (c & 0x3F));
            } else if (c < 0x10000) {
                bytes[n++] = (byte) (0xE0 | (c >> 12));
                bytes[n++] = (byte) (0x80 | ((c >> 6) & 0x3F));
                bytes[n++] = (byte) (0x80 | (c & 0x3F));
            } else {
                bytes[n++] = (byte) (0xF0 | (c >> 18));
                bytes[n++] = (byte) (0x80 | ((c >> 12) & 0x3F));
                bytes[n++] = (byte) (0x80 | ((c >> 6) & 0x3F));
                bytes[n++] = (byte) (0x80 | (c & 0x3F));
            }
        }

        byte[] result = new byte[n];
        System.arraycopy(bytes, 0, result, 0, n);
        return result;
    }

    // a byte that does not belong to a valid sequence becomes U+FFFD
    static String decode(byte[] bytes, int length) {
        StringBuffer text = new StringBuffer(length);
        int i = 0;

        while (i < length) {
            int b = bytes[i] & 0xFF;
            int extra;
            int c;

            if (b < 0x80) {
                text.append((char) b);
                i++;
                continue;
            } else if (b >= 0xC2 && b <= 0xDF) {
                extra = 1;
                c = b & 0x1F;
            } else if (b >= 0xE0 && b <= 0xEF) {
                extra = 2;
                c = b & 0x0F;
            } else if (b >= 0xF0 && b <= 0xF4) {
                extra = 3;
                c = b & 0x07;
            } else {
                text.append('�');
                i++;
                continue;
            }

            int j = 1;

            while (j <= extra && i + j < length && (bytes[i + j] & 0xC0) == 0x80) {
                c = (c << 6) | (bytes[i + j] & 0x3F);
                j++;
            }

            boolean valid = j > extra
                && !(extra == 2 && (c < 0x800 || (c >= 0xD800 && c <= 0xDFFF)))
                && !(extra == 3 && (c < 0x10000 || c > 0x10FFFF));

            if (!valid) {
                text.append('�');
                i += j;
                continue;
            }

            if (c >= 0x10000) {
                c -= 0x10000;
                text.append((char) (0xD800 + (c >> 10)));
                text.append((char) (0xDC00 + (c & 0x3FF)));
            } else {
                text.append((char) c);
            }

            i += j;
        }

        return text.toString();
    }
}
