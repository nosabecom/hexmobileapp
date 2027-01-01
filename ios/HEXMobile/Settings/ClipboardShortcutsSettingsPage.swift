import SwiftUI
import UIKit

/// Settings › Keyboard › Clipboard & Text Shortcuts: the row that opens the page.
struct ClipboardShortcutsSettingsRow: View {
    @State private var showsPage = false

    var body: some View {
        Button {
            showsPage = true
        } label: {
            HStack(spacing: 12) {
                SettingsRowLabel(
                    title: String(localized: "Clipboard & Text Shortcuts"),
                    detail: String(localized: "Saved clips, and short words that type longer text")
                )
                Spacer(minLength: 8)
                Image(systemName: "chevron.right")
                    .font(.subheadline.weight(.medium))
                    .foregroundStyle(HexTheme.textMuted)
            }
            .padding(.horizontal, 16)
            .padding(.vertical, 10)
            .frame(minHeight: 50)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .navigationDestination(isPresented: $showsPage) {
            ClipboardShortcutsSettingsPage()
        }
    }
}

/// The Text Shortcuts to add, change and delete, and the keyboard's saved clips to pin, copy and
/// delete. Both are in the App Group, where the keyboard's Clipboard panel reads them.
struct ClipboardShortcutsSettingsPage: View {
    @Environment(\.scenePhase) private var scenePhase
    @State private var shortcuts: [TextShortcutEntry] = []
    @State private var clips: [ClipboardEntry] = []
    @State private var historyOn = ClipboardHistorySettings().isEnabled
    @State private var editing: ShortcutDraft?
    @State private var copiedID: UUID?
    @State private var confirmingClear = false

    private var hasUnpinned: Bool { clips.contains { !$0.pinned } }

    var body: some View {
        SettingsPageScaffold(title: "Clipboard & Text Shortcuts") {
            SettingsSectionHeader(title: "Text Shortcuts")
            shortcutsCard
            Text("Type a shortcut and press space, or tap it in the keyboard's Clipboard › Shortcuts.")
                .font(.footnote)
                .foregroundStyle(HexTheme.textMuted)
                .fixedSize(horizontal: false, vertical: true)
                .padding(.horizontal, 16)

            SettingsSectionHeader(title: "Clipboard")
            SettingsCard {
                SettingsToggleRow(
                    title: String(localized: "Clipboard history"),
                    detail: String(localized: "Keeps recent copies and dictations on this device. Turning it off deletes saved clips."),
                    isOn: Binding(
                        get: { historyOn },
                        set: { on in
                            ClipboardHistorySettings().setEnabled(on, store: .shared)
                            refresh()
                        }
                    )
                )
            }
            if !clips.isEmpty { clipsCard }
        }
        .onAppear(perform: refresh)
        // The keyboard may have saved something while Hex was away.
        .onChange(of: scenePhase) { _, phase in
            if phase == .active { refresh() }
        }
        .sheet(item: $editing, onDismiss: refresh) { draft in
            TextShortcutEditor(draft: draft)
        }
    }

    // MARK: - Shortcuts

    private var shortcutsCard: some View {
        SettingsCard {
            ForEach(shortcuts) { shortcut in
                HStack(spacing: 4) {
                    Button {
                        editing = ShortcutDraft(shortcut)
                    } label: {
                        HStack(spacing: 12) {
                            Text(shortcut.trigger)
                                .font(.callout.monospaced().weight(.semibold))
                                .foregroundStyle(HexTheme.textBase)
                                .lineLimit(1)
                                .padding(.horizontal, 8)
                                .padding(.vertical, 4)
                                .background(HexTheme.layer02, in: RoundedRectangle(cornerRadius: 7, style: .continuous))
                            Text(shortcut.expansion)
                                .font(.callout)
                                .foregroundStyle(HexTheme.textBase)
                                .lineLimit(2)
                                .multilineTextAlignment(.leading)
                            Spacer(minLength: 4)
                        }
                        .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    .accessibilityHint(Text("Edits this shortcut"))

                    iconButton("trash", label: String(localized: "Delete \(shortcut.trigger)")) {
                        TextShortcutStore.shared.delete(id: shortcut.id)
                        refresh()
                    }
                }
                .padding(.leading, 16)
                .padding(.trailing, 8)
                .padding(.vertical, 6)
                .frame(minHeight: 50)

                SettingsDivider()
            }

            Button {
                editing = ShortcutDraft()
            } label: {
                Label("Add shortcut", systemImage: "plus")
                    .font(.body)
                    .foregroundStyle(HexTheme.textBase)
                    .frame(maxWidth: .infinity, minHeight: 50, alignment: .leading)
                    .padding(.horizontal, 16)
                    .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .disabled(shortcuts.count >= TextShortcutStore.maxShortcuts)
        }
    }

    // MARK: - Clips

    private var clipsCard: some View {
        SettingsCard {
            ForEach(clips) { clip in
                clipRow(clip)
                SettingsDivider()
            }

            Button {
                confirmingClear = true
            } label: {
                Text("Clear unpinned")
                    .font(.body)
                    .foregroundStyle(hasUnpinned ? HexTheme.danger : HexTheme.textFaint)
                    .frame(maxWidth: .infinity, minHeight: 50, alignment: .leading)
                    .padding(.horizontal, 16)
                    .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .disabled(!hasUnpinned)
            .confirmationDialog("Clear unpinned clips and dictations?", isPresented: $confirmingClear, titleVisibility: .visible) {
                Button("Clear unpinned", role: .destructive) {
                    ClipboardHistoryStore.shared.clearUnpinnedClips()
                    ClipboardHistoryStore.shared.clearUnpinnedDictations()
                    refresh()
                }
            }
        }
    }

    private func clipRow(_ clip: ClipboardEntry) -> some View {
        HStack(spacing: 2) {
            VStack(alignment: .leading, spacing: 3) {
                Text(clip.previewText.isEmpty ? clip.text : clip.previewText)
                    .font(.callout)
                    .foregroundStyle(HexTheme.textBase)
                    .lineLimit(2)
                Text(clip.kind == .dictation
                    ? String(localized: "Dictation · \(ClipboardCleaner.relativeTime(for: clip.createdAt))")
                    : ClipboardCleaner.relativeTime(for: clip.createdAt))
                    .font(.footnote)
                    .foregroundStyle(HexTheme.textMuted)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .accessibilityElement(children: .combine)

            iconButton(
                clip.pinned ? "pin.fill" : "pin",
                label: clip.pinned ? String(localized: "Unpin") : String(localized: "Pin"),
                tint: clip.pinned ? HexTheme.warmMic : HexTheme.textMuted
            ) {
                ClipboardHistoryStore.shared.reload()
                ClipboardHistoryStore.shared.setPinned(!clip.pinned, id: clip.id)
                refresh()
            }
            iconButton(copiedID == clip.id ? "checkmark" : "doc.on.doc", label: String(localized: "Copy")) {
                UIPasteboard.general.string = clip.text
                KeyboardClipboardTracker().markOwnedCopy()
                copiedID = clip.id
            }
            iconButton("trash", label: String(localized: "Delete")) {
                ClipboardHistoryStore.shared.reload()
                ClipboardHistoryStore.shared.delete(id: clip.id)
                refresh()
            }
        }
        .padding(.leading, 16)
        .padding(.trailing, 8)
        .padding(.vertical, 8)
        .frame(minHeight: 50)
    }

    private func iconButton(
        _ symbol: String,
        label: String,
        tint: Color = HexTheme.textMuted,
        action: @escaping () -> Void
    ) -> some View {
        Button(action: action) {
            Image(systemName: symbol)
                .font(.subheadline.weight(.medium))
                .foregroundStyle(tint)
                .frame(width: 40, height: 40)
                .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel(Text(label))
    }

    private func refresh() {
        shortcuts = TextShortcutStore.shared.reload()
        ClipboardHistoryStore.shared.reload()
        clips = ClipboardHistoryStore.shared.filtered(.all)
        historyOn = ClipboardHistorySettings().isEnabled
    }
}

/// A shortcut being added (`shortcutID` nil) or changed.
private struct ShortcutDraft: Identifiable {
    let id = UUID()
    var shortcutID: UUID?
    var trigger = ""
    var expansion = ""

    init() {}

    init(_ shortcut: TextShortcutEntry) {
        shortcutID = shortcut.id
        trigger = shortcut.trigger
        expansion = shortcut.expansion
    }
}

private struct TextShortcutEditor: View {
    @Environment(\.dismiss) private var dismiss
    @State var draft: ShortcutDraft
    @FocusState private var triggerFocused: Bool

    /// What keeps it from being saved, once there's something to say.
    private var problem: String? {
        let trigger = draft.trigger.trimmingCharacters(in: .whitespacesAndNewlines)
        if trigger.contains(where: \.isWhitespace) { return String(localized: "A shortcut can't have spaces") }
        if trigger.count > TextShortcutStore.maxTriggerLength
            || draft.expansion.count > TextShortcutStore.maxExpansionLength { return String(localized: "Too long") }
        if let match = TextShortcutStore.shared.match(forWord: trigger), match.id != draft.shortcutID {
            return String(localized: "You already have this shortcut")
        }
        return nil
    }

    private var canSave: Bool {
        problem == nil && TextShortcutStore.cleaned(trigger: draft.trigger, expansion: draft.expansion) != nil
    }

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 12) {
                    field("Shortcut, such as omw") {
                        TextField("Shortcut, such as omw", text: $draft.trigger)
                            .textInputAutocapitalization(.never)
                            .autocorrectionDisabled()
                            .focused($triggerFocused)
                    }
                    field("Text it types") {
                        TextField("Text it types", text: $draft.expansion, axis: .vertical)
                            .lineLimit(2...8)
                    }
                    if let problem {
                        Text(problem)
                            .font(.footnote)
                            .foregroundStyle(HexTheme.textMuted)
                            .padding(.horizontal, 16)
                    }
                }
                .padding(.horizontal, HexTheme.pageMargin)
                .padding(.top, 12)
            }
            .background(HexTheme.bgDeep.ignoresSafeArea())
            .navigationTitle(draft.shortcutID == nil ? Text("New shortcut") : Text("Edit shortcut"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Cancel") { dismiss() }
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button("Save", action: save)
                        .disabled(!canSave)
                }
            }
        }
        .presentationDetents([.medium, .large])
        .preferredColorScheme(.dark)
        .onAppear { triggerFocused = draft.shortcutID == nil }
    }

    private func field(_ label: LocalizedStringKey, @ViewBuilder content: () -> some View) -> some View {
        content()
            .font(.body)
            .foregroundStyle(HexTheme.textBase)
            .accessibilityLabel(Text(label))
            .padding(.horizontal, 16)
            .padding(.vertical, 13)
            .background(HexTheme.bgBase, in: RoundedRectangle(cornerRadius: HexTheme.cardRadius, style: .continuous))
    }

    private func save() {
        let store = TextShortcutStore.shared
        let saved = if let id = draft.shortcutID {
            store.update(id: id, trigger: draft.trigger, expansion: draft.expansion)
        } else {
            store.add(trigger: draft.trigger, expansion: draft.expansion) != nil
        }
        if saved { dismiss() }
    }
}
