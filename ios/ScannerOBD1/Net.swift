import Foundation
import Darwin

/// Низкоуровневые операции с TCP-сокетами (BSD sockets). Все вызовы блокирующие, с таймаутами.
enum Net {
    private static func reason(_ e: Int32) -> String {
        switch e {
        case ECONNREFUSED: return "порт закрыт"
        case ENETUNREACH, EHOSTUNREACH, EHOSTDOWN, ENETDOWN: return "недоступен"
        case ETIMEDOUT: return "нет ответа"
        default: return "ошибка \(e)"
        }
    }

    /// IPv4-адрес и маска интерфейса Wi-Fi (en0). Пустая строка, если телефон не в Wi-Fi.
    static func wifiAddress() -> String {
        var result = ""
        var ifaddr: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&ifaddr) == 0, let first = ifaddr else { return "" }
        defer { freeifaddrs(ifaddr) }
        var ptr: UnsafeMutablePointer<ifaddrs>? = first
        while let cur = ptr {
            let ifa = cur.pointee
            if let sa = ifa.ifa_addr, sa.pointee.sa_family == UInt8(AF_INET) {
                let name = String(cString: ifa.ifa_name)
                if name == "en0" {
                    var host = [CChar](repeating: 0, count: Int(NI_MAXHOST))
                    if getnameinfo(sa, socklen_t(sa.pointee.sa_len), &host, socklen_t(host.count), nil, 0, NI_NUMERICHOST) == 0 {
                        result = String(cString: host)
                    }
                }
            }
            ptr = ifa.ifa_next
        }
        return result
    }

    /// Подключение с таймаутом. Возвращает дескриптор (>= 0) либо -1 и причину.
    static func open(_ ip: String, _ port: Int, timeoutMs: Int) -> (fd: Int32, err: String?) {
        let fd = socket(AF_INET, SOCK_STREAM, 0)
        if fd < 0 { return (-1, "socket") }
        var one: Int32 = 1
        setsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, &one, socklen_t(MemoryLayout<Int32>.size))
        setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &one, socklen_t(MemoryLayout<Int32>.size))
        // принудительно через Wi-Fi: сеть адаптера без интернета, иначе iOS может уйти в сотовую
        var idx = if_nametoindex("en0")
        if idx != 0 {
            setsockopt(fd, IPPROTO_IP, IP_BOUND_IF, &idx, socklen_t(MemoryLayout<UInt32>.size))
        }
        let flags = fcntl(fd, F_GETFL, 0)
        _ = fcntl(fd, F_SETFL, flags | O_NONBLOCK)

        var addr = sockaddr_in()
        addr.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
        addr.sin_family = sa_family_t(AF_INET)
        addr.sin_port = UInt16(port).bigEndian
        if inet_pton(AF_INET, ip, &addr.sin_addr) != 1 {
            Darwin.close(fd)
            return (-1, "неверный адрес")
        }
        let r = withUnsafePointer(to: &addr) { p -> Int32 in
            p.withMemoryRebound(to: sockaddr.self, capacity: 1) { sp in
                Darwin.connect(fd, sp, socklen_t(MemoryLayout<sockaddr_in>.size))
            }
        }
        if r != 0 {
            let e = errno
            if e != EINPROGRESS {
                Darwin.close(fd)
                return (-1, reason(e))
            }
            var pfd = pollfd(fd: fd, events: Int16(POLLOUT), revents: 0)
            let pr = Darwin.poll(&pfd, 1, Int32(timeoutMs))
            if pr == 0 {
                Darwin.close(fd)
                return (-1, "нет ответа")
            }
            if pr < 0 {
                let e2 = errno
                Darwin.close(fd)
                return (-1, reason(e2))
            }
            var soerr: Int32 = 0
            var len = socklen_t(MemoryLayout<Int32>.size)
            getsockopt(fd, SOL_SOCKET, SO_ERROR, &soerr, &len)
            if soerr != 0 {
                Darwin.close(fd)
                return (-1, reason(soerr))
            }
        }
        return (fd, nil)
    }

    static func closeFd(_ fd: Int32) {
        if fd >= 0 { Darwin.close(fd) }
    }

    static func writeAll(_ fd: Int32, _ data: [UInt8]) -> Bool {
        var sent = 0
        var spins = 0
        while sent < data.count {
            let n = data.withUnsafeBytes { raw -> Int in
                send(fd, raw.baseAddress! + sent, data.count - sent, 0)
            }
            if n < 0 {
                if errno == EAGAIN || errno == EWOULDBLOCK {
                    spins += 1
                    if spins > 500 { return false }
                    usleep(2000)
                    continue
                }
                return false
            }
            sent += n
        }
        return true
    }

    /// Ровно n байт или nil (таймаут / соединение закрыто).
    static func readFully(_ fd: Int32, _ n: Int, timeoutMs: Int) -> [UInt8]? {
        if n == 0 { return [] }
        var buf = [UInt8](repeating: 0, count: n)
        var got = 0
        let deadline = Date().addingTimeInterval(Double(timeoutMs) / 1000.0)
        while got < n {
            let left = Int(deadline.timeIntervalSinceNow * 1000.0)
            if left <= 0 { return nil }
            var pfd = pollfd(fd: fd, events: Int16(POLLIN), revents: 0)
            let pr = Darwin.poll(&pfd, 1, Int32(left))
            if pr <= 0 { return nil }
            let r = buf.withUnsafeMutableBytes { raw -> Int in
                recv(fd, raw.baseAddress! + got, n - got, 0)
            }
            if r <= 0 { return nil }
            got += r
        }
        return buf
    }

    /// Выбросить устаревшие байты, пришедшие между запросами.
    static func drain(_ fd: Int32) {
        var tmp = [UInt8](repeating: 0, count: 256)
        while true {
            let n = tmp.withUnsafeMutableBytes { raw -> Int in
                recv(fd, raw.baseAddress!, 256, MSG_DONTWAIT)
            }
            if n <= 0 { break }
        }
    }

    /// nil, если порт открыт; иначе короткая причина.
    static func probe(_ ip: String, _ port: Int, timeoutMs: Int) -> String? {
        let c = open(ip, port, timeoutMs: timeoutMs)
        if c.fd >= 0 {
            closeFd(c.fd)
            return nil
        }
        return c.err ?? "ошибка"
    }
}
