import Foundation

enum JustinCoreError: LocalizedError {
    case notInitialized
    case encodingFailed
    case decodingFailed(String)
    case rpcError(code: String, message: String)

    var errorDescription: String? {
        switch self {
        case .notInitialized:
            return "JustinCore chưa được khởi tạo."
        case .encodingFailed:
            return "Không thể mã hóa yêu cầu JSON."
        case .decodingFailed(let detail):
            return "Không thể giải mã phản hồi: \(detail)"
        case .rpcError(_, let message):
            return message
        }
    }
}

private struct RpcErrorPayload: Decodable {
    let code: String
    let message: String
}

private struct RpcEnvelope<T: Decodable>: Decodable {
    let ok: Bool
    let data: T?
    let error: RpcErrorPayload?
}

private struct InitResult: Decodable {
    let initialized: Bool
}

final class JustinCoreBridge {
    static let shared = JustinCoreBridge()

    private let queue = DispatchQueue(label: "vn.justindo.tv.core", qos: .userInitiated, attributes: .concurrent)
    private let initLock = NSLock()
    private var initialized = false

    private let decoder = JSONDecoder()

    private init() {}

    var dataDirectoryURL: URL {
        let fm = FileManager.default
        let base = fm.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
            ?? fm.temporaryDirectory
        let dir = base.appendingPathComponent("JustinTVCore", isDirectory: true)
        if !fm.fileExists(atPath: dir.path) {
            try? fm.createDirectory(at: dir, withIntermediateDirectories: true)
        }
        return dir
    }

    func ensureInitialized() throws {
        initLock.lock()
        defer { initLock.unlock() }
        if initialized { return }

        let dirPath = dataDirectoryURL.path
        let raw = dirPath.withCString { cPath -> String in
            guard let ptr = jt_init(cPath, false) else {
                return #"{"ok":false,"error":{"code":"NULL_PTR","message":"jt_init returned null"}}"#
            }
            defer { jt_free_string(ptr) }
            return String(cString: ptr)
        }
        guard let data = raw.data(using: .utf8) else {
            throw JustinCoreError.decodingFailed("invalid utf8")
        }
        let localDecoder = JSONDecoder()
        let env = try localDecoder.decode(RpcEnvelope<InitResult>.self, from: data)
        guard env.ok else {
            throw JustinCoreError.rpcError(
                code: env.error?.code ?? "INIT_FAILED",
                message: env.error?.message ?? "Khởi tạo lõi Rust thất bại"
            )
        }
        initialized = true
    }

    func call<T: Decodable>(_ cmd: String, payload: [String: Any] = [:], as type: T.Type = T.self) async throws -> T {
        let reqObj: [String: Any] = ["cmd": cmd, "payload": payload]
        guard JSONSerialization.isValidJSONObject(reqObj),
              let reqData = try? JSONSerialization.data(withJSONObject: reqObj),
              let reqStr = String(data: reqData, encoding: .utf8) else {
            throw JustinCoreError.encodingFailed
        }

        let rawResult: Result<String, Error> = await withCheckedContinuation { cont in
            queue.async {
                do {
                    try self.ensureInitialized()
                    let output = reqStr.withCString { cStr -> String in
                        guard let ptr = jt_call(cStr) else {
                            return #"{"ok":false,"error":{"code":"NULL_PTR","message":"jt_call returned null"}}"#
                        }
                        defer { jt_free_string(ptr) }
                        return String(cString: ptr)
                    }
                    cont.resume(returning: .success(output))
                } catch {
                    cont.resume(returning: .failure(error))
                }
            }
        }

        let raw: String
        switch rawResult {
        case .success(let str):
            raw = str
        case .failure(let err):
            throw err
        }

        guard let respData = raw.data(using: .utf8) else {
            throw JustinCoreError.decodingFailed("invalid utf8")
        }
        let localDecoder = JSONDecoder()
        do {
            let env = try localDecoder.decode(RpcEnvelope<T>.self, from: respData)
            if env.ok, let value = env.data {
                return value
            }
            throw JustinCoreError.rpcError(
                code: env.error?.code ?? "RPC_ERROR",
                message: env.error?.message ?? "Lỗi không xác định từ lõi Rust"
            )
        } catch let err as JustinCoreError {
            throw err
        } catch {
            throw JustinCoreError.decodingFailed(error.localizedDescription)
        }
    }
}
