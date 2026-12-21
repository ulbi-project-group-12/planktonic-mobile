import Foundation
import Testing

@testable import AppCore

struct AttachmentRepairMiddlewareTests {
    @Test func zeroAndOneByteCountsAndPixelSizesSurviveTheRepair() throws {
        let file = "00000000-0000-4000-8000-0000000000a1"
        let body = Data(#"{"messages":[{"attachments":[{"fileId":"\#(file)","name":"p.png","mime":"image/png","size":0,"status":"READY","width":1,"height":500}]}],"hasMore":false}"#.utf8)

        let repaired = try #require(JSONSerialization.jsonObject(with: AttachmentRepairMiddleware.repairingAttachments(in: body)) as? [String: Any])
        let messages = try #require(repaired["messages"] as? [[String: Any]])
        let attachments = try #require(messages.first?["attachments"] as? [[String: Any]])

        #expect(attachments.count == 1)
        #expect(attachments.first?["size"] as? Int == 0)
        #expect(attachments.first?["width"] as? Int == 1)
    }
}
