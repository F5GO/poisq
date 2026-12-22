import Foundation
import PoisqCore

/// Ответ на GET с диапазоном: статус, полный размер файла (если сервер его сообщил) и тело по мере прихода.
public struct RangeResponse: Sendable {
    public let status: Int
    /// Полный размер файла: из `Content-Range` у 206 или `Content-Length` у 200.
    public let total: Int?
    public let contentType: String
    public let body: AsyncThrowingStream<Data, Error>

    public init(status: Int, total: Int?, contentType: String, body: AsyncThrowingStream<Data, Error>) {
        self.status = status; self.total = total; self.contentType = contentType; self.body = body
    }
}

/// HTTP-загрузка части файла трека. Тело отдаётся кусками, как приходит, и пишется сразу в файл.
public protocol RangeTransport: Sendable {
    /// `end` включительно; nil — до конца файла. `followRedirects` — false для шифротекста по билету:
    /// его берём только с адреса билета, как в офлайн-загрузках.
    func open(_ url: URL, headers: [String: String], start: Int, end: Int?, followRedirects: Bool) async throws -> RangeResponse
}

/// Загрузка через общую сессию приложения (`PoisqHTTP`): то же соединение, что у канала, без кеша URL и cookie.
public final class URLSessionRangeTransport: RangeTransport {
    public static let shared = URLSessionRangeTransport()

    private let session = PoisqHTTP.session

    public func open(_ url: URL, headers: [String: String], start: Int, end: Int?, followRedirects: Bool) async throws -> RangeResponse {
        var request = URLRequest(url: url)
        headers.forEach { request.setValue($1, forHTTPHeaderField: $0) }
        request.setValue("bytes=\(start)-\(end.map(String.init) ?? "")", forHTTPHeaderField: "Range")
        let task = session.dataTask(with: request)
        let delegate = TaskDelegate(followRedirects: followRedirects)
        task.delegate = delegate
        return try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { (head: CheckedContinuation<RangeResponse, Error>) in
                delegate.start(head: head, task: task)
            }
        } onCancel: { task.cancel() }
    }

    private final class TaskDelegate: NSObject, URLSessionDataDelegate, @unchecked Sendable {
        let followRedirects: Bool
        private let lock = NSLock()
        private var head: CheckedContinuation<RangeResponse, Error>?
        private var body: AsyncThrowingStream<Data, Error>.Continuation?

        init(followRedirects: Bool) { self.followRedirects = followRedirects }

        func start(head: CheckedContinuation<RangeResponse, Error>, task: URLSessionDataTask) {
            lock.withLock { self.head = head }
            task.resume()
        }

        func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive response: URLResponse) async -> URLSession.ResponseDisposition {
            let http = response as? HTTPURLResponse
            let status = http?.statusCode ?? 0
            var total: Int?
            if status == 206, let range = http?.value(forHTTPHeaderField: "Content-Range"),
               let slash = range.lastIndex(of: "/") { total = Int(range[range.index(after: slash)...]) }
            else if status == 200, response.expectedContentLength > 0 { total = Int(response.expectedContentLength) }
            var continuation: AsyncThrowingStream<Data, Error>.Continuation!
            let stream = AsyncThrowingStream<Data, Error> { continuation = $0 }
            continuation.onTermination = { _ in dataTask.cancel() }
            let head = lock.withLock { () -> CheckedContinuation<RangeResponse, Error>? in
                body = continuation
                defer { self.head = nil }
                return self.head
            }
            head?.resume(returning: RangeResponse(status: status, total: total,
                                                  contentType: http?.value(forHTTPHeaderField: "Content-Type") ?? "", body: stream))
            return .allow
        }

        func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
            _ = lock.withLock { body }?.yield(data)
        }

        func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
            let (head, body) = lock.withLock { () -> (CheckedContinuation<RangeResponse, Error>?, AsyncThrowingStream<Data, Error>.Continuation?) in
                defer { self.head = nil; self.body = nil }
                return (self.head, self.body)
            }
            head?.resume(throwing: error ?? URLError(.badServerResponse))
            if let error { body?.finish(throwing: error) } else { body?.finish() }
        }

        func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                        newRequest request: URLRequest) async -> URLRequest? {
            followRedirects ? PoisqHTTP.redirect(from: task.originalRequest, to: request) : nil
        }
    }
}
