import Foundation

/// Поиск адаптера в сети Wi-Fi: сначала вероятные адреса, потом вся подсеть телефона (/24).
enum AdapterFinder {
    static func find(priority: [String], subnet: String?, port: Int,
                     log: @escaping (String) -> Void, cancelled: @escaping () -> Bool) -> String? {
        let res = probeAll(priority, port, 600, cancelled)
        for ip in priority {
            let r = res[ip] ?? "ошибка"
            if r.isEmpty {
                log("\(ip):\(port) открыт")
                return ip
            }
            log("\(ip):\(port) \(r)")
        }
        guard let sub = subnet, !cancelled() else { return nil }
        log("Сканирую \(sub)1–254")
        var all = [String]()
        for i in 1...254 {
            let ip = "\(sub)\(i)"
            if !priority.contains(ip) { all.append(ip) }
        }
        let sr = probeAll(all, port, 300, cancelled)
        for ip in all {
            if let r = sr[ip], r.isEmpty {
                log("Найден \(ip):\(port)")
                return ip
            }
        }
        log("В подсети \(sub)* порт \(port) нигде не открыт")
        return nil
    }

    /// "" в результате означает «порт открыт», иначе причина.
    private static func probeAll(_ ips: [String], _ port: Int, _ timeout: Int, _ cancelled: @escaping () -> Bool) -> [String: String] {
        var out = [String: String]()
        let lock = NSLock()
        let sem = DispatchSemaphore(value: 48)
        let group = DispatchGroup()
        let q = DispatchQueue.global(qos: .userInitiated)
        for ip in ips {
            sem.wait()
            group.enter()
            q.async {
                var r: String
                if cancelled() {
                    r = "отменено"
                } else {
                    r = Net.probe(ip, port, timeoutMs: timeout) ?? ""
                }
                lock.lock()
                out[ip] = r
                lock.unlock()
                sem.signal()
                group.leave()
            }
        }
        group.wait()
        return out
    }
}
