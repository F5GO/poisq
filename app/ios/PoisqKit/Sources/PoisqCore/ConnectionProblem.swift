import Foundation
import Security

/// Причина, по которой не удалось связаться с сервером, — в объёме, понятном пользователю.
/// Только объясняет уже случившуюся ошибку: на проверку сертификата и ключа не влияет.
public enum ConnectionProblem: Equatable, Sendable {
    case offline, hostNotFound, timedOut, refused, interrupted
    case certificateMismatch, certificateExpired, certificateUntrusted, tlsFailed
    case redirected, accessDenied, serverDown, unexpectedReply

    /// nil — ошибка не сетевая или причина неизвестна.
    public init?(_ error: any Error) {
        guard let error = error as? URLError else { return nil }
        switch error.code {
        case .notConnectedToInternet, .dataNotAllowed, .internationalRoamingOff: self = .offline
        case .cannotFindHost, .dnsLookupFailed: self = .hostNotFound
        case .timedOut: self = .timedOut
        case .cannotConnectToHost: self = .refused
        case .networkConnectionLost: self = .interrupted
        case .serverCertificateHasBadDate, .serverCertificateNotYetValid: self = .certificateExpired
        case .serverCertificateUntrusted, .serverCertificateHasUnknownRoot:
            // Чужое имя и недоверенный издатель приходят с одним кодом — точную причину знает SecTrust.
            let trust = error.userInfo[NSURLErrorFailingURLPeerTrustErrorKey]
            self = Self.trustProblem(status: trust.flatMap(Self.trustStatus))
        case .secureConnectionFailed: self = .tlsFailed
        default: return nil
        }
    }

    /// HTTP-статус, которого Studio не отдаёт: ответил посредник (CDN, обратный прокси).
    public init(httpStatus: Int) {
        switch httpStatus {
        case 300..<400: self = .redirected
        case 401, 403: self = .accessDenied
        case 500...: self = .serverDown
        default: self = .unexpectedReply
        }
    }

    static func trustProblem(status: Int?) -> ConnectionProblem {
        switch status.flatMap(OSStatus.init(exactly:)) {
        case errSecHostNameMismatch: .certificateMismatch
        case errSecCertificateExpired, errSecCertificateNotValidYet: .certificateExpired
        default: .certificateUntrusted
        }
    }

    private static func trustStatus(_ value: Any) -> Int? {
        let object = value as CFTypeRef
        guard CFGetTypeID(object) == SecTrustGetTypeID() else { return nil }
        var failure: CFError?
        guard !SecTrustEvaluateWithError(object as! SecTrust, &failure), let failure else { return nil }
        return CFErrorGetCode(failure)
    }
}
