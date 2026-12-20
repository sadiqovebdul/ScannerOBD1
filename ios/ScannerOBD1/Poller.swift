import Foundation

/// Опрос адаптера в фоновом потоке и отправка данных в страницу (порт pollLoop из Android-версии).
final class Poller {
    /// Получает готовую JSON-строку для window.onBridgeData.
    var onPush: ((String) -> Void)?
    var visible = true

    private let lock = NSLock()
    private var generation = 0
    private var _wantMode = 0
    private var _appliedMode = -1
    private var logLines = [String]()
    private var phoneIp = ""

    var wantMode: Int {
        get { lock.lock(); defer { lock.unlock() }; return _wantMode }
        set { lock.lock(); _wantMode = newValue == 1 ? 1 : 0; lock.unlock() }
    }
    private var appliedMode: Int {
        get { lock.lock(); defer { lock.unlock() }; return _appliedMode }
        set { lock.lock(); _appliedMode = newValue; lock.unlock() }
    }

    private func current() -> Int { lock.lock(); defer { lock.unlock() }; return generation }
    private func bump() -> Int { lock.lock(); defer { lock.unlock() }; generation += 1; return generation }

    func stop() { _ = bump() }

    func start(ip: String, port: Int, unit: Int) {
        let g = bump()
        let t = Thread { [weak self] in self?.loop(g, ip, port, unit) }
        t.name = "adapter-poll"
        t.qualityOfService = .userInitiated
        t.start()
    }

    // ---- журнал подключения (виден в Настройки → Диагностика связи)
    private func addLog(_ s: String) {
        lock.lock()
        if logLines.last != s {
            logLines.append(s)
            while logLines.count > 16 { logLines.removeFirst() }
        }
        lock.unlock()
    }
    private func clearLog() { lock.lock(); logLines.removeAll(); lock.unlock() }
    private func logCopy() -> [String] { lock.lock(); defer { lock.unlock() }; return logLines }

    private func subnetOf(_ ip: String) -> String? {
        guard let i = ip.lastIndex(of: ".") else { return nil }
        return String(ip[ip.startIndex...i])
    }

    private func candidates(_ lastGood: String) -> [String] {
        let sub = subnetOf(phoneIp)
        var raw = [lastGood, "192.168.4.1"]
        if let s = sub { raw.append(s + "1"); raw.append(s + "254") }
        raw += ["192.168.1.1", "192.168.0.1", "192.168.4.2", "192.168.8.1", "192.168.43.1", "192.168.100.1", "192.168.2.1", "10.0.0.1"]
        var out = [String]()
        for c in raw {
            if c.isEmpty || c == phoneIp || out.contains(c) { continue }
            if let s = sub, !c.hasPrefix(s) { continue }      // имеет смысл только то, что лежит в подсети телефона
            out.append(c)
        }
        return out
    }

    private func sleepMs(_ ms: Int) { Thread.sleep(forTimeInterval: Double(ms) / 1000.0) }

    private func loop(_ gen: Int, _ ipSetting: String, _ port: Int, _ unit: Int) {
        let manual = !(ipSetting.isEmpty || ipSetting == "auto" || ipSetting == "авто")
        let mc = ModbusClient()
        var regs = [Int](repeating: 0, count: ModbusClient.regsSize)
        let cancelled: () -> Bool = { [weak self] in (self?.current() ?? -1) != gen }
        var target: String? = nil
        var everOk = false
        var fails = 0
        var modeTries = 0
        var lastWifi = ""
        appliedMode = -1
        clearLog()
        addLog(manual ? "Адрес задан вручную: \(ipSetting)" : "Автопоиск адаптера, порт \(port)")

        while !cancelled() {
            let wifi = Net.wifiAddress()
            phoneIp = wifi
            if wifi.isEmpty {
                if target != nil || !lastWifi.isEmpty {
                    target = nil
                    lastWifi = ""
                    mc.closeSock()
                }
                addLog("Нет Wi-Fi: подключись к сети адаптера")
                pushData(false, mc, "", regs, everOk, false, wifi: false)
                sleepMs(800)
                continue
            }
            if wifi != lastWifi {
                lastWifi = wifi
                target = nil
                addLog("Wi-Fi: телефон \(wifi)")
            }
            if target == nil {
                if manual {
                    target = ipSetting
                } else {
                    pushData(false, mc, "", regs, everOk, true, wifi: true)
                    let last = UserDefaults.standard.string(forKey: "lastGood") ?? ""
                    let found = AdapterFinder.find(priority: candidates(last), subnet: subnetOf(wifi), port: port,
                                                   log: { [weak self] in self?.addLog($0) }, cancelled: cancelled)
                    if cancelled() { break }
                    guard let f = found else {
                        addLog("Адаптер не найден. Включено ли зажигание? Закрыт ли Virtuino?")
                        addLog("Если iOS спрашивал доступ к локальной сети, он должен быть включён: Настройки → Сканер OBD-1")
                        sleepMs(1200)
                        continue
                    }
                    target = f
                }
                mc.setTarget(target ?? ipSetting, port, unit)
                appliedMode = -1
                fails = 0
            }
            let ok = mc.pollRegs(&regs)
            if cancelled() { break }
            if mc.connected || ok {
                let wm = wantMode
                if appliedMode != wm {
                    let w1 = wm == 0 ? mc.writeCoil(12, false) : mc.writeCoil(14, false)
                    let w2 = wm == 0 ? mc.writeCoil(14, true) : mc.writeCoil(12, true)
                    if w1 && w2 {
                        appliedMode = wm
                        modeTries = 0
                        addLog(wm == 0 ? "Режим: данные ЭБУ (E1+TE2)" : "Режим: диагностика (E1+TE1)")
                    } else {
                        addLog("Не удалось переключить режим: \(mc.lastErr)")
                        modeTries += 1
                        if modeTries >= 3 { appliedMode = wm; modeTries = 0 }
                    }
                }
            }
            if ok {
                fails = 0
                if !everOk {
                    everOk = true
                    addLog("Данные идут: \(target ?? ""), функция \(mc.fc)\(mc.block ? ", блоком" : ", по одному")")
                    if !manual, let t = target { UserDefaults.standard.set(t, forKey: "lastGood") }
                }
            } else {
                fails += 1
                if !mc.lastErr.isEmpty { addLog(mc.lastErr) }
                if !manual && fails >= 12 {
                    addLog("Нет данных от \(target ?? ""), ищу заново")
                    target = nil
                    fails = 0
                    mc.closeSock()
                }
            }
            pushData(ok, mc, target ?? "", regs, everOk, target == nil, wifi: true)
            sleepMs(ok ? 200 : 300)
        }
        mc.closeSock()
    }

    private func pushData(_ ok: Bool, _ mc: ModbusClient, _ ip: String, _ regs: [Int], _ everOk: Bool, _ search: Bool, wifi: Bool) {
        if !visible { return }
        var r = [Int]()
        for a in ModbusClient.regFirst..<(ModbusClient.regFirst + ModbusClient.regCount) { r.append(regs[a]) }
        let o: [String: Any] = [
            "ok": ok, "wifi": wifi, "tcp": mc.connected, "ip": ip, "search": search,
            "phone": phoneIp, "gw": "", "fc": mc.fc, "blk": mc.block,
            "okn": mc.okCount, "errn": mc.errCount, "err": mc.lastErr, "seen": everOk,
            "mode": wantMode, "modeOk": appliedMode == wantMode,
            "log": logCopy(), "r": r
        ]
        if let d = try? JSONSerialization.data(withJSONObject: o, options: []), let s = String(data: d, encoding: .utf8) {
            onPush?(s)
        }
    }
}
