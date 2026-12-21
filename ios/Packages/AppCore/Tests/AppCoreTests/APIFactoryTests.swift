import Foundation
import Testing

@testable import AppCore

struct APIFactoryTests {
    @Test func apiTransportDoesNotCacheOrCarryCookies() {
        let configuration = APIFactory.uncachedTransport().configuration.session.configuration

        #expect(configuration.urlCache == nil)
        #expect(configuration.httpCookieStorage == nil)
        #expect(configuration.urlCredentialStorage == nil)
    }
}
