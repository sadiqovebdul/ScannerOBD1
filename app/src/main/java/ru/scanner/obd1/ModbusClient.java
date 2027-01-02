package ru.scanner.obd1;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;

/**
 * Клиент Modbus TCP для адаптера Toyota-OBD1 Wireless (JDM Scaner, ESP8266).
 * Адреса регистров взяты из проекта Virtuino "Toyota OBD-1 RU v8.0-HL".
 *
 * Читаем регистры 3..14 (впрыск, УОЗ, IAC, обороты, MAP, ОЖ, дроссель, скорость,
 * коррекция смеси, два байта флагов). Адаптер сам определяет, какой код функции
 * он понимает (04 или 03) и умеет ли читать блоком.
 *
 * Без зависимостей от Android: проверяется обычным JVM-тестом.
 */
public class ModbusClient {
    public static final int REG_FIRST = 3;
    public static final int REG_COUNT = 12;
    public static final int REGS_SIZE = 32;

    /** Привязка сокета к нужной сети (на Android: Network.bindSocket). */
    public interface SocketBinder {
        void bind(Socket s) throws IOException;
    }

    private static final int OK = 0, EXC = 1, BAD = 2, TIMEOUT = 3;
    private static final int RESP_TIMEOUT_MS = 1600;   // короткий сбой Wi-Fi не должен рвать соединение: оборванное «в воздухе» оно зависает в адаптере
    private static final int CONNECT_TIMEOUT_MS = 2000;
    private static final long RECONNECT_MS = 1500;

    private Socket sock;
    private InputStream in;
    private OutputStream out;
    private String ip = "192.168.4.1";
    private int port = 502, unit = 1, tid = 0, fc = 0, failStreak = 0;
    private boolean block = true, fcPref = false;
    private long lastTry = 0;
    private SocketBinder binder;
    private boolean hadReply = false;

    public int okCount, errCount;
    public String lastErr = "";

    public synchronized void setTarget(String ip, int port, int unit) {
        close();
        this.ip = ip;
        this.port = port;
        this.unit = unit;
        fc = 0;
        block = true;
        failStreak = 0;
        lastTry = 0;
    }

    public synchronized void setBinder(SocketBinder b) {
        this.binder = b;
    }

    /**
     * Быстрая проверка, открыт ли порт. null, если порт открыт, иначе короткая причина.
     */
    public static String probe(String ip, int port, int timeoutMs, SocketBinder b) {
        Socket s = new Socket();
        try {
            if (b != null) b.bind(s);
            s.connect(new InetSocketAddress(ip, port), timeoutMs);
            try { s.setSoLinger(true, 0); } catch (IOException ignored) { }
            return null;
        } catch (java.net.SocketTimeoutException e) {
            return "нет ответа";
        } catch (IOException e) {
            String m = String.valueOf(e.getMessage());
            if (m.contains("refused") || m.contains("ECONNREFUSED")) return "порт закрыт";
            if (m.contains("nreachable") || m.contains("ENETUNREACH") || m.contains("EHOSTUNREACH")) return "недоступен";
            return "ошибка";
        } finally {
            try { s.close(); } catch (IOException ignored) { }
        }
    }

    public synchronized void close() {
        if (sock != null) {
            // RST вместо FIN: адаптер на ESP8266 обслуживает одного клиента и сразу освобождает место
            try { sock.setSoLinger(true, 0); } catch (IOException ignored) { }
            try { sock.close(); } catch (IOException ignored) { }
        }
        sock = null;
        in = null;
        out = null;
    }

    public synchronized boolean connected() {
        return sock != null && sock.isConnected() && !sock.isClosed();
    }

    public int functionCode() { return fc; }
    public boolean blockMode() { return block; }
    public String ip() { return ip; }

    private boolean ensureConnected() {
        if (connected()) return true;
        long now = System.currentTimeMillis();
        if (lastTry != 0 && now - lastTry < RECONNECT_MS) return false;
        lastTry = now;
        close();
        try {
            Socket s = new Socket();
            if (binder != null) binder.bind(s);
            s.connect(new InetSocketAddress(ip, port), CONNECT_TIMEOUT_MS);
            s.setTcpNoDelay(true);
            try { s.setKeepAlive(true); } catch (IOException ignored) { }
            s.setSoTimeout(RESP_TIMEOUT_MS);
            sock = s;
            in = s.getInputStream();
            out = s.getOutputStream();
            return true;
        } catch (IOException e) {
            lastErr = "TCP " + ip + ":" + port + ": " + (e.getMessage() == null ? "нет связи" : e.getMessage());
            errCount++;
            close();
            return false;
        }
    }

    private void readFully(byte[] b, int off, int len) throws IOException {
        while (len > 0) {
            int n = in.read(b, off, len);
            if (n < 0) throw new IOException("closed");
            off += n;
            len -= n;
        }
    }

    /** Один запрос. Регистры кладёт в dst начиная с dstOff. При исключении Modbus код ошибки в exc[0]. */
    private int request(int fcode, int addr, int qty, int[] dst, int dstOff, int[] exc) {
        try {
            int t = ++tid & 0xFFFF;
            byte[] req = {
                (byte) (t >> 8), (byte) t, 0, 0, 0, 6, (byte) unit, (byte) fcode,
                (byte) (addr >> 8), (byte) addr, (byte) (qty >> 8), (byte) qty
            };
            int stale = in.available();
            while (stale > 0) { in.skip(stale); stale = in.available(); }   // выбросить устаревшие байты
            out.write(req);
            out.flush();

            byte[] head = new byte[9];
            readFully(head, 0, 9);
            // номер транзакции не сверяем: простые серверы на ESP8266 часто отвечают нулём.
            // Запросы идут строго по очереди, а устаревшие байты мы выбрасываем перед каждым запросом.
            if (head[2] != 0 || head[3] != 0) {
                close();
                return BAD;
            }
            int rfc = head[7] & 0xFF;
            if (rfc == (fcode | 0x80)) {
                exc[0] = head[8] & 0xFF;
                return EXC;
            }
            int bc = head[8] & 0xFF;
            if (rfc != fcode || bc != qty * 2) {
                close();
                return BAD;
            }
            byte[] data = new byte[bc];
            readFully(data, 0, bc);
            for (int i = 0; i < qty; i++) {
                dst[dstOff + i] = ((data[2 * i] & 0xFF) << 8) | (data[2 * i + 1] & 0xFF);
            }
            hadReply = true;
            return OK;
        } catch (IOException e) {
            close();
            return TIMEOUT;
        }
    }


    /**
     * Запись одного "койла" (функция 05). У адаптера это тумблеры режима:
     * койл 14 = E1+TE2 (данные ЭБУ), койл 12 = E1+TE1 (диагностика, мигание лампы Check Engine).
     * Номера взяты из проекта Virtuino (кнопки "TE2" и "TE1", Modbus-функция 0, адреса 14 и 12).
     * true, если адаптер подтвердил запись. Причина отказа в lastErr.
     */
    public synchronized boolean writeCoil(int addr, boolean on) {
        for (int attempt = 0; attempt < 2; attempt++) {
            if (!ensureConnected()) { lastTry = 0; continue; }
            try {
                int t = ++tid & 0xFFFF;
                int v = on ? 0xFF00 : 0;
                byte[] req = {
                    (byte) (t >> 8), (byte) t, 0, 0, 0, 6, (byte) unit, 5,
                    (byte) (addr >> 8), (byte) addr, (byte) (v >> 8), (byte) v
                };
                int stale = in.available();
                while (stale > 0) { in.skip(stale); stale = in.available(); }
                out.write(req);
                out.flush();
                byte[] head = new byte[9];
                readFully(head, 0, 9);
                int rfc = head[7] & 0xFF;
                if (rfc == (5 | 0x80)) {
                    lastErr = "запись койла " + addr + ": исключение " + (head[8] & 0xFF);
                    return false;
                }
                if (rfc != 5) { close(); lastErr = "запись койла " + addr + ": битый ответ"; continue; }
                byte[] rest = new byte[3];      // ответ повторяет запрос: адрес (2) + значение (2), один байт уже в head[8]
                readFully(rest, 0, 3);
                return true;
            } catch (IOException e) {
                close();
                lastErr = "запись койла " + addr + ": нет ответа";
                lastTry = 0;
            }
        }
        return false;
    }

    private boolean fail(int st, int exc) {
        switch (st) {
            case TIMEOUT: lastErr = "нет ответа от адаптера"; break;
            case BAD: lastErr = "битый ответ Modbus"; break;
            case EXC: lastErr = "Modbus исключение " + exc; break;
            default: lastErr = "ошибка"; break;
        }
        errCount++;
        if (++failStreak >= 5) {          // переопределим код функции при следующем опросе
            fc = 0;
            block = true;
            failStreak = 0;
            close();
        }
        return false;
    }

    private boolean readSingles(int[] regs) {
        int[] exc = new int[1];
        for (int a = REG_FIRST; a < REG_FIRST + REG_COUNT; a++) {
            int st = request(fc, a, 1, regs, a, exc);
            if (st != OK) return fail(st, exc[0]);
        }
        return true;
    }

    private boolean discover(int[] regs) {
        int[] order = fcPref ? new int[]{3, 4} : new int[]{4, 3};
        int[] tmp = new int[REGS_SIZE];
        int[] exc = new int[1];
        for (int f : order) {                                   // 1) блочное чтение
            int st = request(f, REG_FIRST, REG_COUNT, tmp, REG_FIRST, exc);
            if (st == OK) {
                fc = f; block = true; failStreak = 0;
                System.arraycopy(tmp, REG_FIRST, regs, REG_FIRST, REG_COUNT);
                return true;
            }
            if (st != EXC) { fcPref = !fcPref; return fail(st, exc[0]); }
        }
        for (int f : order) {                                   // 2) по одному регистру
            int st = request(f, 6, 1, tmp, 6, exc);
            if (st == OK) {
                fc = f; block = false;
                if (readSingles(tmp)) {
                    failStreak = 0;
                    System.arraycopy(tmp, REG_FIRST, regs, REG_FIRST, REG_COUNT);
                    return true;
                }
                return false;
            }
            if (st != EXC) { fcPref = !fcPref; return fail(st, exc[0]); }
        }
        lastErr = "адаптер не принял ни 03, ни 04";
        errCount++;
        return false;
    }

    /**
     * Один цикл опроса. regs: массив REGS_SIZE, индекс = адрес регистра. true, если данные свежие.
     * Если адаптер закрывает соединение после каждого ответа, переподключаемся сразу и повторяем запрос.
     */
    public synchronized boolean poll(int[] regs) {
        boolean ok = pollOnce(regs);
        if (!ok && hadReply && !connected()) {
            lastTry = 0;
            ok = pollOnce(regs);
        }
        if (!ok && !connected()) hadReply = false;
        return ok;
    }

    /**
     * Справочные регистры по проекту Virtuino v1.1: 0..2 (в т.ч. 1 = ECU ID) и 16..27 (серийный номер, версия прошивки,
     * ОЖ и напряжение датчика кислорода в виде чисел с плавающей точкой). Не критично: при ошибке просто false.
     */
    public synchronized boolean readInfo(int[] regs) {
        if (!connected() || fc == 0) return false;
        int[] exc = new int[1];
        boolean any = request(fc, 0, 3, regs, 0, exc) == OK;
        if (!connected()) return any;
        if (request(fc, 16, 12, regs, 16, exc) == OK) any = true;
        return any;
    }

    private boolean pollOnce(int[] regs) {
        if (!ensureConnected()) return false;
        if (fc == 0) return discover(regs);
        int[] exc = new int[1];
        if (block) {
            int st = request(fc, REG_FIRST, REG_COUNT, regs, REG_FIRST, exc);
            if (st == OK) { okCount++; failStreak = 0; return true; }
            if (st != EXC) return fail(st, exc[0]);
            block = false;                                      // блок не поддерживается: дальше по одному
        }
        if (!readSingles(regs)) return false;
        okCount++;
        failStreak = 0;
        return true;
    }
}
