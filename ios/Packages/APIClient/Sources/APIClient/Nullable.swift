/// A field of a request body that may be null (UL-879). `scripts/gen-mobile.mjs` gives this type to every
/// such field of the generated client, because the compiler's encoder leaves out an Optional that is nil,
/// and for the API null and absent are different requests:
///
/// - an optional field is `Nullable<Value>?`: nil leaves it out (nothing changes), `.null` sends null (the
///   field is cleared), `.value(x)` sends the value;
/// - a required field is `Nullable<Value>`: it is always sent.
///
/// `Nullable(optional)` turns an Optional into `.null` or its value. Never write `.none` for null: on an
/// optional field that is Optional's own nil, so the field would be absent.
///
/// Requests are only sent. Reading one back takes a null in an optional field for an absent one.
public enum Nullable<Value: Codable & Hashable & Sendable>: Codable, Hashable, Sendable {
    case null
    case value(Value)

    public init(_ value: Value?) {
        self = value.map(Self.value) ?? .null
    }

    public init(from decoder: any Decoder) throws {
        let container = try decoder.singleValueContainer()
        self = container.decodeNil() ? .null : .value(try container.decode(Value.self))
    }

    public func encode(to encoder: any Encoder) throws {
        var container = encoder.singleValueContainer()
        switch self {
        case .null: try container.encodeNil()
        case .value(let value): try container.encode(value)
        }
    }
}
