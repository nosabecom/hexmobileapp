import UIKit

/// The Text editing panel's copy of the text around the cursor. iOS gives a keyboard no way to
/// select in the field, so the selection lives here: the cursor is the field's own, the other end
/// is `anchor`, and the panel's pill shows what's between. The field shares only the text near its
/// cursor and answers a move a moment later, so this keeps what it has seen and adds to it as the
/// field shows more (`sync`).
@MainActor
struct TextEditingSession {
    /// The field's text before and after its cursor, as it reports it.
    struct Report: Equatable {
        var before: String
        var after: String
    }

    enum Sync: Equatable {
        /// The field's cursor is where this copy's is.
        case settled
        /// The field hasn't answered the last move yet.
        case waiting
        /// Still finding out where the cursor is: move it this far and ask again.
        case moves(Int)
        /// The field's text is another: this copy is of no use any more.
        case changed
    }

    /// A step just past the known text, which the field makes only if there's text there.
    private struct Crossing {
        var back: Bool
        var report: Report
        var at: TimeInterval
    }

    /// A step past the known text went unanswered among blank lines, where a field that reports only
    /// its cursor's line looks the same whether it stepped or not. So the cursor goes back to
    /// `place`, beside the nearest character that isn't a line break: there, or one short of it,
    /// tells which it was.
    private struct Probe {
        var back: Bool
        var place: Int
        var report: Report
        var at: TimeInterval
    }

    /// How long a step past the known text may go unanswered before that was the text's end.
    static let edgeTimeout: TimeInterval = 0.12
    /// How long the field may take to answer a move.
    static let lagLimit: TimeInterval = 0.4

    private(set) var text: [Character]
    /// The field's cursor, as a character of `text`.
    private(set) var cursor: Int
    /// The selection's other end while something is being selected.
    var anchor: Int?
    private(set) var knowsStart = false
    private(set) var knowsEnd = false
    private var crossing: Crossing?
    private var probe: Probe?
    /// What the field reported as the last unanswered move was made, and when.
    private var pending: (report: Report, at: TimeInterval)?
    private var lastReport: Report
    /// Where up and down aim along a row, kept across short rows.
    private var goalX: CGFloat?
    private var layout: TrackpadCursor.Layout?

    init(_ report: Report) {
        let before = Array(report.before)
        text = before + Array(report.after)
        cursor = before.count
        lastReport = report
    }

    var selection: Range<Int>? {
        guard let anchor, anchor != cursor else { return nil }
        return min(anchor, cursor)..<max(anchor, cursor)
    }

    var selectedText: String? { selection.map { String(text[$0]) } }

    var isCrossing: Bool { crossing != nil || probe != nil }
    /// A move the field hasn't answered: a step past the known text waits for it.
    var isSettled: Bool { !isCrossing && pending == nil }

    // MARK: - Moves

    /// Moves the cursor within the known text: how far, in the UTF-16 units the field counts.
    mutating func move(to target: Int, at time: TimeInterval, keepingGoal: Bool = false) -> Int {
        let target = min(max(0, target), text.count)
        if !keepingGoal { goalX = nil }
        guard target != cursor else { return 0 }
        let offset = distance(from: cursor, to: target)
        cursor = target
        pending = (lastReport, time)
        return offset
    }

    /// Steps one unit past the known text's start (`back`) or end, to see whether there's more:
    /// the offset, 0 where the text is known to end or the field still owes an answer.
    mutating func cross(back: Bool, at time: TimeInterval) -> Int {
        guard isSettled, cursor == (back ? 0 : text.count), !(back ? knowsStart : knowsEnd) else { return 0 }
        crossing = Crossing(back: back, report: lastReport, at: time)
        return back ? -1 : 1
    }

    /// The start of the cursor's line, as far as it's known.
    var lineStart: Int {
        text[..<cursor].lastIndex(where: \.isNewline).map { $0 + 1 } ?? 0
    }

    var lineEnd: Int {
        text[cursor...].firstIndex(where: \.isNewline) ?? text.count
    }

    /// The place in the row above or below nearest the cursor's own x, or nil past the known rows.
    /// The rows are laid out as the space bar's trackpad lays them out (`TrackpadCursor.Layout`).
    mutating func rowTarget(up: Bool, width: CGFloat) -> Int? {
        let layout = laidOut(width: width)
        let row = layout.row(of: cursor)
        let goal = goalX ?? layout.rows[row].x[cursor - layout.rows[row].start]
        goalX = goal
        let next = up ? row - 1 : row + 1
        guard layout.rows.indices.contains(next) else { return nil }
        return place(goal, in: layout.rows[next])
    }

    /// The place in the cursor's own row nearest the x it came from.
    mutating func goalInRow(width: CGFloat) -> Int {
        let layout = laidOut(width: width)
        return goalX.map { place($0, in: layout.rows[layout.row(of: cursor)]) } ?? cursor
    }

    /// At a wrap the position after the row's last character is the next row's first.
    private func place(_ x: CGFloat, in row: TrackpadCursor.Row) -> Int {
        let position = row.nearest(x)
        return row.wraps && position == row.end && position > row.start ? position - 1 : position
    }

    private mutating func laidOut(width: CGFloat) -> TrackpadCursor.Layout {
        let wrapWidth = TrackpadCursor.wrapWidth(forWidth: width)
        if let layout, layout.wrapWidth == wrapWidth { return layout }
        let made = TrackpadCursor.Layout(
            text: text,
            wrapWidth: wrapWidth,
            lineHeight: FullKeyboardEngine.trackpadFont().lineHeight,
            width: FullKeyboardEngine.trackpadWidth
        )
        layout = made
        return made
    }

    // MARK: - Keeping up with the field

    mutating func sync(_ report: Report, at time: TimeInterval) -> Sync {
        defer { lastReport = report }
        if let probe { return answer(probe, report, at: time) }
        if let crossing {
            if report == crossing.report {
                // No answer: the field ignored the step, and its cursor is where it was.
                guard time - crossing.at >= Self.edgeTimeout else { return .waiting }
                self.crossing = nil
                if (report.before + report.after).allSatisfy(\.isNewline) {
                    let found = crossing.back
                        ? text.firstIndex { !$0.isNewline }
                        : text.lastIndex { !$0.isNewline }.map { $0 + 1 }
                    guard let found else { return .changed }
                    probe = Probe(back: crossing.back, place: found, report: report, at: time)
                    return .moves(distance(from: cursor, to: found))
                }
                if crossing.back { knowsStart = true } else { knowsEnd = true }
                return .settled
            }
            if crossed(back: crossing.back, report) {
                self.crossing = nil
                return .settled
            }
            return time - crossing.at < Self.lagLimit ? .waiting : .changed
        }
        let late = pending.map { time - $0.at >= Self.lagLimit } ?? true
        if let pending, report == pending.report, !late { return .waiting }
        guard matches(report) else { return late ? .changed : .waiting }
        pending = nil
        extend(report)
        return .settled
    }

    /// Reads which side of a line break the probe found the cursor on, then sends it back to where
    /// the step left it.
    private mutating func answer(_ probe: Probe, _ report: Report, at time: TimeInterval) -> Sync {
        let late = time - probe.at >= Self.lagLimit
        if report == probe.report, !late { return .waiting }
        let here: Int
        if let near = probe.back ? report.after.first : report.before.last, !near.isNewline {
            guard near == text[probe.back ? probe.place : probe.place - 1] else { return late ? .changed : .waiting }
            // At `place` itself: the field ignored the step, so the text ends there.
            if probe.back { knowsStart = true } else { knowsEnd = true }
            here = probe.place
        } else if probe.back {
            // One short of it: the step crossed another blank line.
            add(before: ["\n"])
            cursor = 0
            here = probe.place
        } else {
            add(after: ["\n"])
            cursor = text.count
            here = probe.place + 1
        }
        self.probe = nil
        pending = (report, time)
        return .moves(distance(from: here, to: cursor))
    }

    /// From one place in the text to another, in the UTF-16 units the field counts.
    private func distance(from start: Int, to end: Int) -> Int {
        let units = text[min(start, end)..<max(start, end)].reduce(0) { $0 + $1.utf16.count }
        return end > start ? units : -units
    }

    /// Whether the field's text and this copy's agree on both sides of the cursor, as far as both go.
    private func matches(_ report: Report) -> Bool {
        Self.ends(text[..<cursor], Array(report.before)) && Self.starts(text[cursor...], Array(report.after))
    }

    /// The shorter of the two ends the longer.
    private static func ends(_ known: ArraySlice<Character>, _ host: [Character]) -> Bool {
        let count = min(known.count, host.count)
        return known.suffix(count).elementsEqual(host.suffix(count))
    }

    private static func starts(_ known: ArraySlice<Character>, _ host: [Character]) -> Bool {
        let count = min(known.count, host.count)
        return known.prefix(count).elementsEqual(host.prefix(count))
    }

    private mutating func extend(_ report: Report) {
        let before = Array(report.before), after = Array(report.after)
        if after.count > text.count - cursor {
            add(after: after.dropFirst(text.count - cursor))
        }
        if before.count > cursor {
            add(before: before.dropLast(cursor))
        }
    }

    private mutating func add(before more: ArraySlice<Character>) {
        guard !more.isEmpty else { return }
        text.insert(contentsOf: more, at: 0)
        cursor += more.count
        anchor = anchor.map { $0 + more.count }
        knowsStart = false
        layout = nil
    }

    private mutating func add(after more: ArraySlice<Character>) {
        guard !more.isEmpty else { return }
        text.append(contentsOf: more)
        knowsEnd = false
        layout = nil
    }

    /// The field made the step past the known text: adds the character crossed and what it shows
    /// beyond. Its text around the cursor may stop at a line break, so where it shows nothing
    /// between, a line break is what was crossed.
    private mutating func crossed(back: Bool, _ report: Report) -> Bool {
        let before = Array(report.before), after = Array(report.after)
        if back {
            let between: Character
            if let first = after.first {
                guard Self.starts(text[...], Array(after.dropFirst())) else { return false }
                between = first
            } else {
                between = "\n"
            }
            add(before: ArraySlice(before + [between]))
            cursor = before.count
        } else {
            let between: Character
            if let last = before.last {
                guard Self.ends(text[...], Array(before.dropLast())) else { return false }
                between = last
            } else {
                between = "\n"
            }
            let start = text.count
            add(after: ArraySlice([between] + after))
            cursor = start + 1
        }
        return true
    }
}

/// The Text editing panel in the full keyboard (`TextEditingPanelView`): the bar's Edit text tool
/// opens it over the strip and the keys, at the same size. Every key works through the field's
/// proxy, as the keys' own typing does.
@MainActor
extension FullKeyboardView {
    /// The most Select all gathers, and for how long.
    private static var selectAllLimit: Int { 10_000 }
    private static var selectAllTime: TimeInterval { 4 }
    /// A long selection is deleted this many characters at a time, so the keyboard keeps drawing.
    private static var deleteChunk: Int { 200 }

    var isShowingTextEditing: Bool { textEditingPanel != nil }

    // MARK: - The panel

    func openTextEditingPanel() {
        guard textEditingPanel == nil, !showsRecording, !routedTarget.isSearching else { return }
        closeEmojiPanel()
        closeClipboardPanel()
        dismissStyleMenu()
        plane.cancelAllTouches()
        if engine.isSelectionActive { engine.performTrackpadSelectionAction(.cancel) { _ in } }
        engine.commitHangulComposition()
        typingLog?.ui("text_editing_open")

        let panel = TextEditingPanelView()
        panel.palette = palette
        panel.onAction = { [weak self] action, held in self?.performTextEditing(action, heldFor: held) ?? false }
        panel.onClose = { [weak self] in
            // A long selection half deleted finishes first.
            guard let self, !self.textEditingDeletes else { return }
            self.keyFeedback()
            self.typingLog?.ui("text_editing_close")
            self.closeTextEditingPanel()
        }
        insertSubview(panel, belowSubview: callout)
        textEditingPanel = panel
        resetTextEditing()
        if !model.hasFullAccess { textEditingNotice = String(localized: "Cut, Copy and Paste need Full Access") }
        for view in [plane, stripView, hexKey, globeButton] as [UIView] { view.isHidden = true }
        callout.show(nil, label: "")
        accentCallout.isHidden = true
        refreshTextEditingPanel()
        setNeedsLayout()
        layoutIfNeeded()
        UIAccessibility.post(notification: .screenChanged, argument: panel)
    }

    func closeTextEditingPanel() {
        guard let panel = textEditingPanel else { return }
        textEditingPanel = nil
        resetTextEditing()
        panel.tearDown()
        panel.removeFromSuperview()
        for view in [plane, stripView, hexKey] as [UIView] {
            view.isHidden = false
            view.alpha = 1
        }
        engine.textDidChange()
        refreshReturnKey()
        refreshStrip()
        setNeedsLayout()
    }

    func layoutTextEditing() {
        guard let panel = textEditingPanel else { return }
        let layout = engine.layout
        panel.frame = bounds
        panel.metrics = layout.metrics
        panel.horizontalInset = layout.horizontalInset
    }

    private func resetTextEditing() {
        textEditingTask?.cancel()
        textEditingTask = nil
        textEditingDeletes = false
        textEditingSession = nil
        textEditingSelects = false
        textEditingNotice = nil
    }

    /// The field reported its text (`textDidChange`): the panel follows it, and a selection in text
    /// that is no longer there ends.
    func textEditingHostChanged() {
        guard textEditingPanel != nil, textEditingTask == nil else { return }
        syncTextEditing()
        refreshTextEditingPanel()
    }

    private func refreshTextEditingPanel() {
        guard let panel = textEditingPanel else { return }
        let target = engine.target
        let hostSelected = target.selectedText.flatMap { $0.isEmpty ? nil : $0 }
        let selected = hostSelected ?? textEditingSession?.selectedText
        panel.state = TextEditingPanelView.State(
            isSelecting: textEditingSelects,
            status: textEditingNotice ?? selected.map { Self.selectionSummary($0) }
                ?? (textEditingSelects ? String(localized: "Selecting") : nil),
            canCopy: selected != nil && textEditingMayCopy,
            canPaste: model.hasFullAccess && !hidesPasteInPasswordField && clipboard.holdsText,
            returnStyle: ReturnKeyStyle(target.returnKeyType),
            returnIsEnabled: ReturnKeyStyle.isEnabled(automatically: target.enablesReturnKeyAutomatically, hasText: target.hasText)
        )
    }

    /// The pasteboard needs Full Access, and a password never goes there.
    private var textEditingMayCopy: Bool {
        model.hasFullAccess && !ClipboardPrivacy.isPasswordField(
            isSecureTextEntry: engine.target.isSecureTextEntry,
            textContentType: engine.target.textContentType
        )
    }

    /// The selection's text, or its two ends, and how long it is.
    private static func selectionSummary(_ text: String) -> String {
        let line = text.count > 60 ? "\(text.prefix(28))…\(text.suffix(28))" : text
        let shown = String(line.map { $0.isNewline ? " " : $0 })
        return "“\(shown)” · \(text.count)"
    }

    // MARK: - The keys

    /// Does what a key says. False ends a held key's repeats.
    private func performTextEditing(_ action: TextEditingAction, heldFor held: TimeInterval) -> Bool {
        // One thing at a time: a walk through the text, or a long deletion, finishes first.
        guard textEditingPanel != nil, textEditingTask == nil else { return action != .backspace }
        if held == 0 { keyFeedback() } else if action != .backspace { selectionFeedback() }
        if held == 0 {
            textEditingNotice = nil
            typingLog?.ui("text_editing", [TypingLogField("action", .string(String(describing: action)))])
        }
        defer { refreshTextEditingPanel() }
        switch action {
        case .left, .right:
            stepAlong(back: action == .left, by: held > 1.2 ? 3 : 1)
        case .up, .down:
            stepRow(up: action == .up)
        case .lineStart, .lineEnd:
            goToLineEdge(start: action == .lineStart)
        case .toggleSelect:
            toggleSelecting()
        case .selectAll:
            selectAllText()
        case .copy:
            withSettledText { $0.copySelection(cutting: false) }
        case .cut:
            withSettledText { $0.copySelection(cutting: true) }
        case .paste:
            withSettledText { $0.pasteOverSelection() }
        case .backspace:
            return deleteBackward(heldFor: held)
        case .returnKey:
            withSettledText { $0.typeReturn() }
        }
        return true
    }

    /// Runs `work`, which changes the text, once the field has answered the last move; not at all
    /// if its text turned out to be another.
    private func withSettledText(_ work: @escaping @MainActor (FullKeyboardView) -> Void) {
        let hadSelection = textEditingSession?.selection != nil
        let run: @MainActor (FullKeyboardView, Bool) -> Void = { view, settled in
            guard settled || !hadSelection else {
                view.textEditingNotice = String(localized: "The text changed")
                return
            }
            work(view)
        }
        switch syncTextEditing() {
        case .settled: run(self, true)
        case .changed: run(self, false)
        case .waiting, .moves:
            textEditingWalk { view in
                let settled = await view.textEditingSettles()
                guard !Task.isCancelled else { return }
                // The walk is over; the work may start a deletion of its own.
                view.textEditingTask = nil
                run(view, settled)
            }
        }
    }

    // MARK: - Following the field

    private var textEditingClock: TimeInterval { ProcessInfo.processInfo.systemUptime }

    private var textEditingReport: TextEditingSession.Report {
        TextEditingSession.Report(
            before: engine.target.documentContextBeforeInput ?? "",
            after: engine.target.documentContextAfterInput ?? ""
        )
    }

    /// Brings the panel's copy of the text up to date, or starts it again from the field's.
    @discardableResult
    private func syncTextEditing() -> TextEditingSession.Sync {
        let report = textEditingReport
        guard var session = textEditingSession else {
            textEditingSession = TextEditingSession(report)
            return .settled
        }
        var result = session.sync(report, at: textEditingClock)
        // A field just sent or cleared reports nothing, which would match any copy of its text.
        if !engine.target.hasText, !session.text.isEmpty { result = .changed }
        if result == .changed {
            session = TextEditingSession(report)
            textEditingSelects = false
        }
        textEditingSession = session
        if case .moves(let offset) = result {
            sendCursor(offset)
            return .waiting
        }
        return result
    }

    /// Waits for the field to answer the last move. False when its text is another, or the panel
    /// closed meanwhile.
    private func textEditingSettles() async -> Bool {
        for _ in 0..<150 {
            guard !Task.isCancelled, textEditingPanel != nil else { return false }
            switch syncTextEditing() {
            case .settled: return true
            case .changed: return false
            case .waiting, .moves: try? await Task.sleep(for: .milliseconds(10))
            }
        }
        return false
    }

    /// Runs work that has to wait for the field between its moves.
    private func textEditingWalk(_ work: @escaping @MainActor (FullKeyboardView) async -> Void) {
        guard textEditingTask == nil else { return }
        textEditingTask = Task { @MainActor [weak self] in
            guard let self else { return }
            await work(self)
            guard !Task.isCancelled else { return }
            // A deletion the work started has the task now.
            if !self.textEditingDeletes { self.textEditingTask = nil }
            self.refreshTextEditingPanel()
        }
    }

    private func moveCursor(to position: Int, keepingGoal: Bool = false) {
        guard var session = textEditingSession else { return }
        let offset = session.move(to: position, at: textEditingClock, keepingGoal: keepingGoal)
        textEditingSession = session
        sendCursor(offset)
    }

    /// Steps past the known text's edge. False where the text is known to end.
    @discardableResult
    private func crossEdge(back: Bool) -> Bool {
        guard var session = textEditingSession else { return false }
        let offset = session.cross(back: back, at: textEditingClock)
        textEditingSession = session
        sendCursor(offset)
        return offset != 0
    }

    private func sendCursor(_ offset: Int) {
        guard offset != 0 else { return }
        typingLog?.edit("cursor", [
            TypingLogField("offset", .int(offset)),
            TypingLogField("src", .string("text_editing")),
        ])
        engine.trackpadMovedCursor(by: offset)
    }

    /// The field has a selection of its own, made there by touch: an arrow lets go of it.
    private var hostHasSelection: Bool { engine.target.selectedText?.isEmpty == false }

    private func leaveHostSelection(back: Bool) {
        textEditingSession = nil
        textEditingSelects = false
        sendCursor(back ? -1 : 1)
    }

    // MARK: - Moving

    private func stepAlong(back: Bool, by steps: Int) {
        if hostHasSelection { return leaveHostSelection(back: back) }
        syncTextEditing()
        guard let session = textEditingSession, !session.isCrossing else { return }
        let target = min(max(0, session.cursor + (back ? -steps : steps)), session.text.count)
        if target != session.cursor {
            moveCursor(to: target)
        } else {
            // Waited for, so a cursor looking for its place is always put back.
            textEditingWalk { view in
                if view.crossEdge(back: back) { _ = await view.textEditingSettles() }
            }
        }
    }

    private func stepRow(up: Bool) {
        if hostHasSelection { return leaveHostSelection(back: up) }
        syncTextEditing()
        guard textEditingSession?.isCrossing == false else { return }
        if moveToRow(up: up) { return }
        // Past the known rows: to the known text's edge, over it, and on to the same x there.
        textEditingWalk { view in
            for _ in 0..<8 {
                guard let known = view.textEditingSession?.text.count else { return }
                view.moveCursor(to: up ? 0 : known, keepingGoal: true)
                guard await view.textEditingSettles(), let now = view.textEditingSession else { return }
                guard now.text.count > known else { break }
                if view.moveToRow(up: up) { return }
            }
            guard view.crossEdge(back: up) else { return }
            let known = view.textEditingSession?.text.count ?? 0
            guard await view.textEditingSettles(), var session = view.textEditingSession,
                  session.text.count > known else { return }
            let target = session.goalInRow(width: view.bounds.width)
            view.textEditingSession = session
            view.moveCursor(to: target, keepingGoal: true)
        }
    }

    /// A row up or down among the known ones; false when there's none.
    private func moveToRow(up: Bool) -> Bool {
        guard var session = textEditingSession else { return false }
        let target = session.rowTarget(up: up, width: bounds.width)
        textEditingSession = session
        guard let target else { return false }
        moveCursor(to: target, keepingGoal: true)
        return true
    }

    /// To the start or end of the cursor's line, going on while the field shows more of it.
    private func goToLineEdge(start: Bool) {
        if hostHasSelection { return leaveHostSelection(back: start) }
        syncTextEditing()
        guard let session = textEditingSession, !session.isCrossing else { return }
        moveCursor(to: start ? session.lineStart : session.lineEnd)
        guard let edge = textEditingSession, edge.cursor == (start ? 0 : edge.text.count) else { return }
        textEditingWalk { view in
            for _ in 0..<40 {
                guard await view.textEditingSettles(), let session = view.textEditingSession else { return }
                let target = start ? session.lineStart : session.lineEnd
                guard target != session.cursor else { return }
                view.moveCursor(to: target)
            }
        }
    }

    // MARK: - Selecting

    private func toggleSelecting() {
        syncTextEditing()
        textEditingSelects.toggle()
        let cursor = textEditingSession?.cursor
        textEditingSession?.anchor = textEditingSelects ? cursor : nil
    }

    /// Walks to the text's start and on to its end, gathering what the field shows on the way.
    private func selectAllText() {
        guard engine.target.hasText else {
            textEditingNotice = String(localized: "Nothing to select")
            return
        }
        let leavesSelection = hostHasSelection
        if leavesSelection { leaveHostSelection(back: false) } else { syncTextEditing() }
        textEditingSelects = false
        textEditingSession?.anchor = nil
        textEditingNotice = String(localized: "Selecting…")
        textEditingWalk { view in
            if leavesSelection {
                // Let the field drop its own selection before reading what's around the cursor.
                try? await Task.sleep(for: .milliseconds(80))
                guard !Task.isCancelled else { return }
                view.syncTextEditing()
            }
            let deadline = view.textEditingClock + Self.selectAllTime
            var reachedEnds = true
            for back in [true, false] {
                let reached = await view.walkToEdge(back: back, deadline: deadline)
                reachedEnds = reachedEnds && reached
            }
            guard !Task.isCancelled else { return }
            view.textEditingNotice = nil
            guard let session = view.textEditingSession, !session.text.isEmpty,
                  session.isSettled, session.cursor == session.text.count else {
                view.textEditingNotice = String(localized: "Couldn't select everything")
                return
            }
            view.textEditingSession?.anchor = 0
            view.textEditingSelects = true
            if !reachedEnds {
                view.textEditingNotice = String(localized: "Selected only the nearest \(session.text.count) characters")
            }
        }
    }

    /// Whether the cursor got to the text's start or end: not when the field stops answering or the
    /// text is too long.
    private func walkToEdge(back: Bool, deadline: TimeInterval) async -> Bool {
        while let session = textEditingSession {
            moveCursor(to: back ? 0 : session.text.count)
            guard await textEditingSettles(), let now = textEditingSession else { return false }
            guard now.cursor == (back ? 0 : now.text.count) else { continue }
            if back ? now.knowsStart : now.knowsEnd { return true }
            guard textEditingClock < deadline, now.text.count < Self.selectAllLimit else { return false }
            crossEdge(back: back)
            guard await textEditingSettles() else { return false }
        }
        return false
    }

    private func copySelection(cutting: Bool) {
        let hostSelected = hostHasSelection ? engine.target.selectedText : nil
        guard textEditingMayCopy, let text = hostSelected ?? textEditingSession?.selectedText else { return }
        UIPasteboard.general.string = text
        clipboard.markOwnedCopy()
        // The reader passes over Hex's own copies, so this one is kept here.
        if clipboardHistoryEnabled, !isSensitiveClipboardField { clipboardStore.addClip(text) }
        if cutting {
            removeSelection { $0.textEditingNotice = String(localized: "Cut") }
        } else {
            textEditingNotice = String(localized: "Copied")
            textEditingSession?.anchor = nil
            textEditingSelects = false
        }
    }

    // MARK: - Changing the text

    /// False once it deleted a selection, so a key held a little long takes nothing more.
    private func deleteBackward(heldFor held: TimeInterval) -> Bool {
        if held > 0 {
            keyFeedback()
            textEditingSession = nil
            engine.repeatDelete(heldFor: held)
            return true
        }
        if hostHasSelection || textEditingSession?.selection != nil {
            withSettledText { $0.removeSelection { _ in } }
            return false
        }
        textEditingSession = nil
        textEditingSelects = false
        engine.deleteBackward(takesSwipeBack: false, source: "text_editing")
        return true
    }

    /// Takes the selection out, if there is one, then does the rest.
    private func removeSelection(then finish: @escaping @MainActor (FullKeyboardView) -> Void) {
        if hostHasSelection {
            // One delete takes the field's own selection.
            return deleteCharacters(1, then: finish)
        }
        guard let session = textEditingSession, let range = session.selection, let text = session.selectedText else {
            return finish(self)
        }
        moveCursor(to: range.upperBound)
        typingLog?.edit("delete", [
            text.count <= 80 ? TypingLogField("deleted", .string(text)) : TypingLogField("deletedCount", .int(text.count)),
            TypingLogField("src", .string("text_editing")),
        ])
        deleteCharacters(range.count, then: finish)
    }

    private func deleteCharacters(_ count: Int, then finish: @escaping @MainActor (FullKeyboardView) -> Void) {
        textEditingSession = nil
        textEditingSelects = false
        // A cursor moved a moment ago: the field's report is from before it.
        engine.forgetTextAroundKeys()
        let first = min(count, Self.deleteChunk)
        deleteFromField(first)
        guard count > first else {
            engine.didEdit()
            return finish(self)
        }
        let document = engine.target.documentIdentifier
        textEditingDeletes = true
        textEditingTask = Task { @MainActor [weak self] in
            var left = count - first
            while left > 0 {
                try? await Task.sleep(for: .milliseconds(12))
                // Never in another field.
                guard let self, !Task.isCancelled, self.engine.target.documentIdentifier == document else { break }
                let next = min(left, Self.deleteChunk)
                self.deleteFromField(next)
                left -= next
            }
            guard let self, !Task.isCancelled else { return }
            self.textEditingTask = nil
            self.textEditingDeletes = false
            self.textEditingSession = nil
            self.engine.forgetTextAroundKeys()
            self.engine.didEdit()
            if left == 0 { finish(self) }
            self.refreshTextEditingPanel()
        }
    }

    private func deleteFromField(_ count: Int) {
        engine.withOwnEdit {
            for _ in 0..<count { engine.target.deleteBackward() }
        }
    }

    /// Reads the clipboard first: a paste iOS refuses leaves the selection where it is.
    private func pasteOverSelection() {
        guard model.hasFullAccess, !hidesPasteInPasswordField else { return }
        let pasteboard = UIPasteboard.general
        let start = ProcessInfo.processInfo.systemUptime
        let read = KeyboardClipboardTracker.read(pasteboard)
        let duration = ProcessInfo.processInfo.systemUptime - start
        let text = read.flatMap { $0.isEmpty ? nil : $0 }
        let refused = text == nil && (pasteboard.hasStrings || pasteboard.hasURLs)
        // Keeps count for the strip's hint and Hex's banner, as the strip's Paste does.
        let pointsToSetting = clipboard.shouldPointToAllowPaste(readDuration: duration, refused: refused)
        guard let text else {
            textEditingNotice = refused ? String(localized: "Allow paste in Settings › Apps › Hex") : String(localized: "Nothing to paste")
            return
        }
        clipboard.markPasted()
        recordManualPasteIfEnabled(text, changeCount: pasteboard.changeCount)
        if !pointsToSetting, duration < KeyboardClipboardTracker.askedReadDuration {
            clipboard.recordSilentPaste(pasteboard: pasteboard)
        }
        hasUnpastedCopy = false
        removeSelection { view in
            view.typingLog?.edit("paste", [TypingLogField("inserted", .string(text))])
            view.noteInsertForUndo(text, after: view.engine.typingContext)
            view.engine.forgetTextAroundKeys()
            view.engine.target.insertText(text)
            view.textEditingSession = nil
            view.engine.textDidChange()
            view.typingLog?.context("paste")
            view.onTextEdit?()
        }
    }

    private func typeReturn() {
        let target = engine.target
        guard ReturnKeyStyle.isEnabled(automatically: target.enablesReturnKeyAutomatically, hasText: target.hasText) else { return }
        removeSelection { view in
            view.textEditingSession = nil
            view.textEditingSelects = false
            view.engine.onReturn?()
            view.engine.insert("\n", source: "text_editing")
        }
    }
}
