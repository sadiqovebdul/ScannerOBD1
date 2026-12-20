import Foundation

/// Клиент Modbus TCP для адаптера Toyota-OBD1 Wireless (порт Java-версии ModbusClient).
/// Регистры 3..14: впрыск, УОЗ, IAC, обороты, MAP, ОЖ, дроссель, скорость, смесь B1/B2, флаги 1 и 2.
/// Используется только из одного потока опроса.
final class ModbusClient {
    static let regFirst = 3
    static let regCount = 12
    static let regsSize = 32

    private enum St { case ok, exc, bad, timeout }

    private var fd: Int32 = -1
    private(set) var ip = "192.168.4.1"
    private var port = 502
    private var unit = 1
    private var tid = 0
    private(set) var fc = 0
    private var failStreak = 0
    private(set) var block = true
    private var fcPref = false
    private var lastTry: TimeInterval = 0
    private var hadReply = false

    private(set) var okCount = 0
    private(set) var errCount = 0
    private(set) var lastErr = ""

    var connected: Bool { return fd >= 0 }

    func setTarget(_ ip: String, _ port: Int, _ unit: Int) {
        closeSock()
        self.ip = ip
        self.port = port
        self.unit = unit
        fc = 0
        block = true
        failStreak = 0
        lastTry = 0
    }

    func closeSock() {
        Net.closeFd(fd)
        fd = -1
    }

    private func now() -> TimeInterval { return Date().timeIntervalSince1970 }

    private func ensureConnected() -> Bool {
        if connected { return true }
        let t = now()
        if lastTry != 0 && t - lastTry < 1.5 { return false }
        lastTry = t
        closeSock()
        let c = Net.open(ip, port, timeoutMs: 2000)
        if c.fd >= 0 {
            fd = c.fd
            return true
        }
        lastErr = "TCP \(ip):\(port): \(c.err ?? "нет связи")"
        errCount += 1
        return false
    }

    private func request(_ fcode: Int, _ addr: Int, _ qty: Int, _ dst: inout [Int], _ dstOff: Int) -> (St, Int) {
        tid = (tid + 1) & 0xFFFF
        let req: [UInt8] = [UInt8(tid >> 8), UInt8(tid & 0xFF), 0, 0, 0, 6, UInt8(unit & 0xFF), UInt8(fcode & 0xFF),
                            UInt8((addr >> 8) & 0xFF), UInt8(addr & 0xFF), UInt8((qty >> 8) & 0xFF), UInt8(qty & 0xFF)]
        Net.drain(fd)
        if !Net.writeAll(fd, req) {
            closeSock()
            return (.timeout, 0)
        }
        guard let head = Net.readFully(fd, 9, timeoutMs: 700) else {
            closeSock()
            return (.timeout, 0)
        }
        // номер транзакции не сверяем: простые серверы на ESP8266 часто отвечают нулём
        if head[2] != 0 || head[3] != 0 {
            closeSock()
            return (.bad, 0)
        }
        let rfc = Int(head[7])
        if rfc == (fcode | 0x80) { return (.exc, Int(head[8])) }
        let bc = Int(head[8])
        if rfc != fcode || bc != qty * 2 {
            closeSock()
            return (.bad, 0)
        }
        guard let data = Net.readFully(fd, bc, timeoutMs: 700) else {
            closeSock()
            return (.timeout, 0)
        }
        for i in 0..<qty {
            dst[dstOff + i] = (Int(data[2 * i]) << 8) | Int(data[2 * i + 1])
        }
        hadReply = true
        return (.ok, 0)
    }

    /// Запись койла (функция 05): 14 = E1+TE2 (данные ЭБУ), 12 = E1+TE1 (диагностика).
    func writeCoil(_ addr: Int, _ on: Bool) -> Bool {
        for _ in 0..<2 {
            if !ensureConnected() {
                lastTry = 0
                continue
            }
            tid = (tid + 1) & 0xFFFF
            let v = on ? 0xFF00 : 0
            let req: [UInt8] = [UInt8(tid >> 8), UInt8(tid & 0xFF), 0, 0, 0, 6, UInt8(unit & 0xFF), 5,
                                UInt8((addr >> 8) & 0xFF), UInt8(addr & 0xFF), UInt8((v >> 8) & 0xFF), UInt8(v & 0xFF)]
            Net.drain(fd)
            if !Net.writeAll(fd, req) {
                closeSock()
                lastErr = "запись койла \(addr): нет ответа"
                lastTry = 0
                continue
            }
            guard let head = Net.readFully(fd, 9, timeoutMs: 700) else {
                closeSock()
                lastErr = "запись койла \(addr): нет ответа"
                lastTry = 0
                continue
            }
            let rfc = Int(head[7])
            if rfc == (5 | 0x80) {
                lastErr = "запись койла \(addr): исключение \(head[8])"
                return false
            }
            if rfc != 5 {
                closeSock()
                lastErr = "запись койла \(addr): битый ответ"
                continue
            }
            _ = Net.readFully(fd, 3, timeoutMs: 700)     // хвост эха: адрес и значение
            return true
        }
        return false
    }

    private func fail(_ st: St, _ exc: Int) -> Bool {
        switch st {
        case .timeout: lastErr = "нет ответа от адаптера"
        case .bad: lastErr = "битый ответ Modbus"
        case .exc: lastErr = "Modbus исключение \(exc)"
        case .ok: lastErr = "ошибка"
        }
        errCount += 1
        failStreak += 1
        if failStreak >= 5 {          // переопределим код функции при следующем опросе
            fc = 0
            block = true
            failStreak = 0
            closeSock()
        }
        return false
    }

    private func readSingles(_ regs: inout [Int]) -> Bool {
        for a in ModbusClient.regFirst..<(ModbusClient.regFirst + ModbusClient.regCount) {
            let r = request(fc, a, 1, &regs, a)
            if r.0 != .ok { return fail(r.0, r.1) }
        }
        return true
    }

    private func discover(_ regs: inout [Int]) -> Bool {
        let order = fcPref ? [3, 4] : [4, 3]
        var tmp = [Int](repeating: 0, count: ModbusClient.regsSize)
        for f in order {                                   // 1) блочное чтение
            let r = request(f, ModbusClient.regFirst, ModbusClient.regCount, &tmp, ModbusClient.regFirst)
            if r.0 == .ok {
                fc = f
                block = true
                failStreak = 0
                regs = tmp
                return true
            }
            if r.0 != .exc {
                fcPref.toggle()
                return fail(r.0, r.1)
            }
        }
        for f in order {                                   // 2) по одному регистру
            let r = request(f, 6, 1, &tmp, 6)
            if r.0 == .ok {
                fc = f
                block = false
                if readSingles(&tmp) {
                    failStreak = 0
                    regs = tmp
                    return true
                }
                return false
            }
            if r.0 != .exc {
                fcPref.toggle()
                return fail(r.0, r.1)
            }
        }
        lastErr = "адаптер не принял ни 03, ни 04"
        errCount += 1
        return false
    }

    /// Один цикл опроса. regs: массив regsSize, индекс = адрес регистра. true, если данные свежие.
    func pollRegs(_ regs: inout [Int]) -> Bool {
        var ok = pollOnce(&regs)
        if !ok && hadReply && !connected {
            lastTry = 0
            ok = pollOnce(&regs)
        }
        if !ok && !connected { hadReply = false }
        return ok
    }

    private func pollOnce(_ regs: inout [Int]) -> Bool {
        if !ensureConnected() { return false }
        if fc == 0 { return discover(&regs) }
        if block {
            let r = request(fc, ModbusClient.regFirst, ModbusClient.regCount, &regs, ModbusClient.regFirst)
            if r.0 == .ok {
                okCount += 1
                failStreak = 0
                return true
            }
            if r.0 != .exc { return fail(r.0, r.1) }
            block = false                                      // блок не поддерживается: дальше по одному
        }
        if !readSingles(&regs) { return false }
        okCount += 1
        failStreak = 0
        return true
    }
}
