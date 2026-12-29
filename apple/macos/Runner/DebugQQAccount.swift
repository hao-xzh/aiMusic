#if DEBUG || PIPO_LOCAL_PROFILE || PIPO_LOCAL_RELEASE
import CryptoKit
import FlutterMacOS
import Foundation
import LocalAuthentication
import Security

// Local, ad-hoc signed Mac builds share the same sandbox and storage.
// Never let a background restore ask the user to unlock a previous build's item.
final class DebugQQAccount {
  private let channel: FlutterMethodChannel
  private let queue = DispatchQueue(label: "app.pipo.flutter.qq.storage")

  init(_ messenger: FlutterBinaryMessenger) {
    channel = FlutterMethodChannel(name: "app.pipo.flutter/qq.debug", binaryMessenger: messenger)
    channel.setMethodCallHandler { [queue] call, result in
      queue.async {
        let response: Any?
        do {
          switch call.method {
          case "read": response = try Self.read()
          case "write":
            guard let account = call.arguments as? String, !account.isEmpty else {
              throw StorageError.invalid
            }
            try Self.write(account)
            response = nil
          case "delete":
            try Self.delete()
            response = nil
          default: response = FlutterMethodNotImplemented
          }
        } catch {
          response = FlutterError(code: "qqStorageUnavailable", message: nil, details: nil)
        }
        DispatchQueue.main.async { result(response) }
      }
    }
  }

  private enum StorageError: Error { case unavailable, invalid }

  // Use the system HPKE implementation. The persisted key representation
  // is hardware-wrapped, not an export of the Secure Enclave private key.
  private enum Record: Codable {
    case sealed(key: Data, encapsulation: Data, ciphertext: Data)
    case keychain
    case signedOut
  }

  private static let info = Data("app.pipo.flutter/qq.debug/v1".utf8)

  private static func location(create: Bool) throws -> URL {
    let manager = FileManager.default
    var directory = try manager.url(
      for: .applicationSupportDirectory, in: .userDomainMask, appropriateFor: nil, create: create
    ).appendingPathComponent("PipoDebugAccount", isDirectory: true)
    if create {
      try manager.createDirectory(
        at: directory, withIntermediateDirectories: true, attributes: [.posixPermissions: 0o700])
      var values = URLResourceValues()
      values.isExcludedFromBackup = true
      try directory.setResourceValues(values)
    }
    return directory.appendingPathComponent("qq.dat")
  }

  private static func save(_ record: Record) throws {
    let location = try location(create: true)
    let encoder = PropertyListEncoder()
    encoder.outputFormat = .binary
    try encoder.encode(record).write(to: location, options: .atomic)
  }

  private static func quietContext() -> LAContext {
    let context = LAContext()
    context.interactionNotAllowed = true
    return context
  }

  private static func read() throws -> String? {
    let url = try location(create: false)
    guard FileManager.default.fileExists(atPath: url.path) else {
      return try readExistingAccount()
    }
    let record = try PropertyListDecoder().decode(Record.self, from: Data(contentsOf: url))
    return try open(record)
  }

  private static func open(_ record: Record) throws -> String? {
    switch record {
    case .signedOut: return nil
    case .keychain: return try withKeychain(legacy: false) { try fetch($0) }
    case let .sealed(key, encapsulation, ciphertext):
      guard #available(macOS 14, *) else { throw StorageError.unavailable }
      let privateKey = try SecureEnclave.P256.KeyAgreement.PrivateKey(
        dataRepresentation: key, authenticationContext: quietContext())
      var recipient = try HPKE.Recipient(
        privateKey: privateKey, ciphersuite: .P256_SHA256_AES_GCM_256,
        info: info, encapsulatedKey: encapsulation)
      let data = try recipient.open(ciphertext)
      guard let value = String(data: data, encoding: .utf8), !value.isEmpty else {
        throw StorageError.invalid
      }
      return value
    }
  }

  private static func write(_ account: String) throws {
    guard #available(macOS 14, *), SecureEnclave.isAvailable else {
      // Macs without HPKE or a Secure Enclave retain protected keychain storage.
      try saveToKeychain(account)
      return
    }
    let privateKey = try SecureEnclave.P256.KeyAgreement.PrivateKey(
      authenticationContext: quietContext())
    var sender = try HPKE.Sender(
      recipientKey: privateKey.publicKey, ciphersuite: .P256_SHA256_AES_GCM_256, info: info)
    let ciphertext = try sender.seal(Data(account.utf8))
    let key = privateKey.dataRepresentation
    // Verify the actual hardware can reopen this representation before
    // committing. A failed sign-in must not replace a usable record.
    let record = Record.sealed(
      key: key, encapsulation: sender.encapsulatedKey, ciphertext: ciphertext)
    guard try open(record) == account else { throw StorageError.invalid }
    try save(record)
  }

  private static func delete() throws {
    let url = try location(create: false)
    if FileManager.default.fileExists(atPath: url.path),
       case .keychain = try PropertyListDecoder().decode(Record.self, from: Data(contentsOf: url)) {
      try withKeychain(legacy: false) { query in
        let status = SecItemDelete(query as CFDictionary)
        guard status == errSecSuccess || status == errSecItemNotFound else {
          throw StorageError.unavailable
        }
      }
    }
    // Do not resurrect an older account from either legacy store on relaunch.
    try save(.signedOut)
  }

  // The file-based keychain used by early debug builds has an interaction
  // flag predates LAContext. Restore the flag after this synchronous operation.
  private static func withKeychain<T>(
    legacy: Bool, _ operation: ([CFString: Any]) throws -> T
  ) throws -> T {
    var interaction = DarwinBoolean(true)
    guard SecKeychainGetUserInteractionAllowed(&interaction) == errSecSuccess,
          SecKeychainSetUserInteractionAllowed(false) == errSecSuccess else {
      throw StorageError.unavailable
    }
    defer { SecKeychainSetUserInteractionAllowed(interaction.boolValue) }
    return try operation([
      kSecClass: kSecClassGenericPassword,
      kSecAttrService: legacy ? "app.pipo.flutter.qq.debug" : "app.pipo.flutter.qq.debug.v2",
      kSecAttrAccount: "pipo.qq.account",
      kSecUseDataProtectionKeychain: false,
      kSecUseAuthenticationContext: quietContext(),
    ])
  }

  private static func fetch(_ query: [CFString: Any], primary: Bool = false) throws -> String? {
    var request = query
    request[kSecReturnData] = true
    request[kSecMatchLimit] = kSecMatchLimitOne
    var item: CFTypeRef?
    let status = SecItemCopyMatching(request as CFDictionary, &item)
    if status == errSecItemNotFound || (primary && status == errSecMissingEntitlement) {
      return nil
    }
    guard status == errSecSuccess, let data = item as? Data,
          let account = String(data: data, encoding: .utf8), !account.isEmpty else {
      throw StorageError.unavailable
    }
    return account
  }

  private static func readExistingAccount() throws -> String? {
    if let value = try fetch([
      kSecClass: kSecClassGenericPassword,
      kSecAttrService: "flutter_secure_storage_service",
      kSecAttrAccount: "pipo.qq.account",
      kSecUseDataProtectionKeychain: true,
      kSecUseAuthenticationContext: quietContext(),
    ], primary: true) { return value }
    return try withKeychain(legacy: true) { try fetch($0) }
  }

  private static func saveToKeychain(_ account: String) throws {
    try withKeychain(legacy: false) { query in
      let value = [kSecValueData: Data(account.utf8)]
      var status = SecItemUpdate(query as CFDictionary, value as CFDictionary)
      if status == errSecItemNotFound {
        status = SecItemAdd(query.merging(value) { _, new in new } as CFDictionary, nil)
      }
      guard status == errSecSuccess else { throw StorageError.unavailable }
    }
    try save(.keychain)
  }
}
#endif
