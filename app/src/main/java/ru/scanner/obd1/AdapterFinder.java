package ru.scanner.obd1;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Поиск адаптера в сети Wi-Fi: сначала вероятные адреса (шлюз, 192.168.4.1 и др.),
 * потом проверка всех адресов подсети телефона на открытый порт Modbus.
 * Без зависимостей от Android.
 */
public class AdapterFinder {
    public interface Log {
        void line(String s);
    }

    public interface Cancel {
        boolean cancelled();
    }

    private static final int PRIORITY_TIMEOUT_MS = 600;
    private static final int SCAN_TIMEOUT_MS = 300;

    /**
     * @param priority адреса для проверки в первую очередь (по порядку важности)
     * @param subnet   префикс подсети вида "192.168.4." для полного сканирования, либо null
     * @return адрес с открытым портом или null
     */
    public static String find(List<String> priority, String subnet, final int port, final ModbusClient.SocketBinder binder,
                              Log log, final Cancel cancel) {
        ExecutorService pool = Executors.newFixedThreadPool(48);
        try {
            // 1) вероятные адреса
            Map<String, String> res = probeAll(pool, priority, port, binder, PRIORITY_TIMEOUT_MS, cancel);
            for (String ip : priority) {
                String r = res.get(ip);
                if (r == null) {
                    log.line(ip + ":" + port + " открыт");
                    return ip;
                }
                log.line(ip + ":" + port + " " + r);
            }
            if (subnet == null || cancel.cancelled()) return null;

            // 2) вся подсеть
            log.line("Сканирую " + subnet + "1–254");
            List<String> all = new ArrayList<String>();
            for (int i = 1; i <= 254; i++) {
                String ip = subnet + i;
                if (!priority.contains(ip)) all.add(ip);
            }
            Map<String, String> sr = probeAll(pool, all, port, binder, SCAN_TIMEOUT_MS, cancel);
            for (String ip : all) {
                if (sr.get(ip) == null && sr.containsKey(ip)) {
                    log.line("Найден " + ip + ":" + port);
                    return ip;
                }
            }
            log.line("В подсети " + subnet + "* порт " + port + " нигде не открыт");
            return null;
        } finally {
            pool.shutdownNow();
        }
    }

    private static Map<String, String> probeAll(ExecutorService pool, List<String> ips, final int port,
                                                final ModbusClient.SocketBinder binder, final int timeout, final Cancel cancel) {
        Map<String, Future<String>> fut = new LinkedHashMap<String, Future<String>>();
        for (final String ip : ips) {
            fut.put(ip, pool.submit(new Callable<String>() {
                @Override
                public String call() {
                    if (cancel.cancelled()) return "отменено";
                    return ModbusClient.probe(ip, port, timeout, binder);
                }
            }));
        }
        Map<String, String> out = new LinkedHashMap<String, String>();
        for (Map.Entry<String, Future<String>> e : fut.entrySet()) {
            try {
                out.put(e.getKey(), e.getValue().get());
            } catch (Exception ex) {
                out.put(e.getKey(), "ошибка");
            }
        }
        return out;
    }
}
