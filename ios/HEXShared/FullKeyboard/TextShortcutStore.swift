import Foundation

/// One Text Shortcut: a short trigger ("omw") and the text it stands for ("On my way!").
nonisolated struct TextShortcutEntry: Identifiable, Codable, Equatable, Sendable {
    let id: UUID
    var trigger: String
    var expansion: String

    init(id: UUID = UUID(), trigger: String, expansion: String) {
        self.id = id
        self.trigger = trigger
        self.expansion = expansion
    }
}

/// Settings › Keyboard › Clipboard & Text Shortcuts: the shortcuts, kept in the App Group so Hex
/// edits them and the keyboard reads them. The keyboard offers them in the Clipboard panel's
/// Shortcuts tab, and types one in place of its trigger as the word ends, as it does iOS's own
/// text replacements (`FullKeyboardView.syncTextShortcuts`).
@MainActor
final class TextShortcutStore {
    nonisolated static let defaultsKey = "keyboard.textShortcuts"
    nonisolated static let maxShortcuts = 200
    nonisolated static let maxTriggerLength = 32
    nonisolated static let maxExpansionLength = 2_000

    static let shared = TextShortcutStore()

    private let defaults: UserDefaults?
    private(set) var entries: [TextShortcutEntry] = []

    init(defaults: UserDefaults? = KeyboardBridge.sharedDefaults) {
        self.defaults = defaults
        reload()
    }

    /// What a list nobody has changed yet holds. The ids are fixed: the list isn't written until
    /// its first change, so the app and the keyboard each make their own copy of it.
    nonisolated static let examples: [TextShortcutEntry] = [
        example("6F6D7700-0000-4000-8000-000000000001", "omw", String(localized: "On my way!")),
        example("6F6D7700-0000-4000-8000-000000000002", "ty", String(localized: "Thank you!")),
        example("6F6D7700-0000-4000-8000-000000000003", "brb", String(localized: "Be right back!")),
    ]

    private nonisolated static func example(_ id: String, _ trigger: String, _ expansion: String) -> TextShortcutEntry {
        TextShortcutEntry(id: UUID(uuidString: id) ?? UUID(), trigger: trigger, expansion: expansion)
    }

    /// Reads the list again, as the other process may have changed it. A keyboard iOS keeps from
    /// the App Group (no Full Access) reads nothing there and gets the examples; they are never
    /// written from here, so they can't replace the list Hex saved.
    @discardableResult
    func reload() -> [TextShortcutEntry] {
        if let data = defaults?.data(forKey: Self.defaultsKey) {
            // A list that can't be read stays as it is in memory rather than turn into the examples.
            if let saved = try? JSONDecoder().decode([TextShortcutEntry].self, from: data) { entries = saved }
        } else {
            entries = Self.examples
        }
        return entries
    }

    /// Adds a shortcut, or gives the one with this trigger its new text. Nil, changing nothing,
    /// when either is empty or too long, the trigger holds a space, or the list is full.
    @discardableResult
    func add(trigger: String, expansion: String) -> TextShortcutEntry? {
        guard let (trigger, expansion) = Self.cleaned(trigger: trigger, expansion: expansion) else { return nil }
        reload()
        if let index = self.index(ofTrigger: trigger) {
            entries[index].trigger = trigger
            entries[index].expansion = expansion
            save()
            return entries[index]
        }
        guard entries.count < Self.maxShortcuts else { return nil }
        let entry = TextShortcutEntry(trigger: trigger, expansion: expansion)
        entries.append(entry)
        save()
        return entry
    }

    /// Changes a shortcut. False, changing nothing, where `add` would refuse it or another
    /// shortcut already has the trigger.
    @discardableResult
    func update(id: UUID, trigger: String, expansion: String) -> Bool {
        guard let (trigger, expansion) = Self.cleaned(trigger: trigger, expansion: expansion) else { return false }
        reload()
        guard let index = entries.firstIndex(where: { $0.id == id }),
              self.index(ofTrigger: trigger).map({ $0 == index }) ?? true else { return false }
        entries[index].trigger = trigger
        entries[index].expansion = expansion
        save()
        return true
    }

    func delete(id: UUID) {
        reload()
        let before = entries.count
        entries.removeAll { $0.id == id }
        if entries.count != before { save() }
    }

    /// The shortcut a typed word is the trigger of, whatever its case.
    func match(forWord word: String) -> TextShortcutEntry? {
        self.index(ofTrigger: word.trimmingCharacters(in: .whitespacesAndNewlines)).map { entries[$0] }
    }

    private func index(ofTrigger trigger: String) -> Int? {
        let key = trigger.lowercased()
        return entries.firstIndex { $0.trigger.lowercased() == key }
    }

    /// Both trimmed, or nil when they can't make a shortcut.
    nonisolated static func cleaned(trigger: String, expansion: String) -> (trigger: String, expansion: String)? {
        let trigger = trigger.trimmingCharacters(in: .whitespacesAndNewlines)
        let expansion = expansion.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trigger.isEmpty, trigger.count <= maxTriggerLength, !trigger.contains(where: \.isWhitespace),
              !expansion.isEmpty, expansion.count <= maxExpansionLength else { return nil }
        return (trigger, expansion)
    }

    private func save() {
        guard let data = try? JSONEncoder().encode(entries) else { return }
        defaults?.set(data, forKey: Self.defaultsKey)
    }
}
