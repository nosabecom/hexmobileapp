import UIKit

/// What a key of the Text editing panel does.
enum TextEditingAction: Equatable {
    case up, down, left, right, lineStart, lineEnd
    case toggleSelect, selectAll
    case cut, copy, paste
    case backspace, returnKey

    /// Held down, the key does it again and again.
    var repeats: Bool {
        switch self {
        case .up, .down, .left, .right, .backspace: true
        default: false
        }
    }
}

/// The Text editing panel (the bar's Edit text tool): a cursor pad with Select in its middle on
/// the left, and Select all, Cut, Copy, Paste, Backspace and Return on the right. Takes the
/// place of the strip and the keys at the keyboard's own size, as `ClipboardPanelView` does. What
/// the keys do to the text is `FullKeyboardView+TextEditing`.
@MainActor
final class TextEditingPanelView: UIView {
    /// What the panel shows of the text and the field.
    struct State: Equatable {
        var isSelecting = false
        /// The pill in the bar: what's selected, or why something didn't happen.
        var status: String?
        /// Something is selected and may be copied.
        var canCopy = false
        var canPaste = false
        var returnStyle = ReturnKeyStyle(.default)
        var returnIsEnabled = true
    }

    var palette = FullKeyboardPalette(isDark: false) { didSet { if palette != oldValue { applyPalette() } } }
    var metrics = KeyboardMetrics.portrait { didSet { if metrics != oldValue { setNeedsLayout() } } }
    var horizontalInset: CGFloat = 0 { didSet { if horizontalInset != oldValue { setNeedsLayout() } } }
    var state = State() { didSet { if state != oldValue { applyState() } } }

    /// A key was pressed, or is still held (`heldFor` seconds; 0 as it goes down). False ends a
    /// held key's repeats.
    var onAction: ((TextEditingAction, TimeInterval) -> Bool)?
    var onClose: (() -> Void)?

    private let backButton = UIButton(type: .custom)
    private let titleLabel = UILabel()
    private let statusPill = UIView()
    private let statusLabel = UILabel()
    private let doneButton = UIButton(type: .custom)
    private let topSeparator = UIView()

    private let upKey = TextEditingKey(.up, symbol: "arrow.up", label: String(localized: "Up"))
    private let downKey = TextEditingKey(.down, symbol: "arrow.down", label: String(localized: "Down"))
    private let leftKey = TextEditingKey(.left, symbol: "arrow.left", label: String(localized: "Left"))
    private let rightKey = TextEditingKey(.right, symbol: "arrow.right", label: String(localized: "Right"))
    private let lineStartKey = TextEditingKey(.lineStart, symbol: "arrow.left.to.line", label: String(localized: "Line start"))
    private let lineEndKey = TextEditingKey(.lineEnd, symbol: "arrow.right.to.line", label: String(localized: "Line end"))
    private let selectKey = TextEditingKey(.toggleSelect, title: String(localized: "Select"), label: String(localized: "Select"))
    private let selectAllKey = TextEditingKey(.selectAll, symbol: "character.textbox", title: String(localized: "Select all"), label: String(localized: "Select all"))
    private let cutKey = TextEditingKey(.cut, symbol: "scissors", title: String(localized: "Cut"), label: String(localized: "Cut"))
    private let copyKey = TextEditingKey(.copy, symbol: "doc.on.doc", title: String(localized: "Copy"), label: String(localized: "Copy"))
    private let pasteKey = TextEditingKey(.paste, symbol: "doc.on.clipboard", title: String(localized: "Paste"), label: String(localized: "Paste"))
    private let backspaceKey = TextEditingKey(.backspace, symbol: "delete.left", label: String(localized: "Delete"))
    private let returnKey = TextEditingKey(.returnKey, symbol: "return", label: String(localized: "Return"))

    private var keys: [TextEditingKey] {
        [
            lineStartKey, upKey, lineEndKey, leftKey, selectKey, rightKey, downKey,
            selectAllKey, cutKey, copyKey, pasteKey, backspaceKey, returnKey,
        ]
    }

    override init(frame: CGRect) {
        super.init(frame: frame)
        // Clear to the eye, but every point takes touches in a keyboard extension.
        backgroundColor = .keyboardTouchFill
        isOpaque = false

        backButton.setImage(
            UIImage(systemName: "chevron.backward", withConfiguration: UIImage.SymbolConfiguration(pointSize: 15, weight: .semibold)),
            for: .normal
        )
        backButton.accessibilityLabel = String(localized: "Back to keyboard")
        titleLabel.text = String(localized: "Text editing")
        titleLabel.font = .systemFont(ofSize: 14.5, weight: .semibold)
        titleLabel.accessibilityTraits = .header
        statusPill.layer.cornerCurve = .continuous
        statusPill.isUserInteractionEnabled = false
        statusPill.isHidden = true
        statusLabel.font = .monospacedDigitSystemFont(ofSize: 12, weight: .medium)
        statusLabel.lineBreakMode = .byTruncatingMiddle
        statusLabel.textAlignment = .center
        statusPill.addSubview(statusLabel)
        doneButton.layer.cornerCurve = .continuous
        for button in [backButton, doneButton] {
            button.addAction(UIAction { [weak self] _ in self?.onClose?() }, for: .touchUpInside)
        }
        topSeparator.isUserInteractionEnabled = false
        for view in [backButton, titleLabel, statusPill, doneButton, topSeparator] as [UIView] { addSubview(view) }

        for key in keys {
            key.onPress = { [weak self] action, held in self?.onAction?(action, held) ?? false }
            addSubview(key)
        }
        applyPalette()
        applyState()
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) { fatalError() }

    /// Lets go of a held key.
    func tearDown() {
        for key in keys { key.endHold() }
    }

    // MARK: - Looks

    private func applyPalette() {
        backButton.tintColor = palette.textBase
        titleLabel.textColor = palette.textBase
        topSeparator.backgroundColor = palette.separator
        statusPill.backgroundColor = palette.chipFill
        statusLabel.textColor = palette.textBase
        var config = UIButton.Configuration.plain()
        config.title = String(localized: "Done")
        config.baseForegroundColor = .white
        config.contentInsets = NSDirectionalEdgeInsets(top: 0, leading: 12, bottom: 0, trailing: 12)
        config.titleTextAttributesTransformer = UIConfigurationTextAttributesTransformer { attributes in
            var out = attributes
            out.font = UIFont.systemFont(ofSize: 13, weight: .semibold)
            return out
        }
        doneButton.configuration = config
        doneButton.backgroundColor = palette.actionFill
        for key in keys { key.palette = palette }
    }

    private func applyState() {
        selectKey.isLit = state.isSelecting
        cutKey.isEnabled = state.canCopy
        copyKey.isEnabled = state.canCopy
        pasteKey.isEnabled = state.canPaste
        returnKey.symbol = state.returnStyle.symbol
        returnKey.accessibilityLabel = state.returnStyle.accessibilityLabel
        returnKey.isLit = state.returnStyle.isAction
        returnKey.isEnabled = state.returnIsEnabled
        statusLabel.text = state.status
        statusPill.isHidden = state.status == nil
        setNeedsLayout()
    }

    // MARK: - Layout

    private static let widest: CGFloat = 760

    override func layoutSubviews() {
        super.layoutSubviews()
        let room = max(0, bounds.width - 2 * horizontalInset)
        let width = min(room, Self.widest)
        let column = CGRect(x: horizontalInset + (room - width) / 2, y: 0, width: width, height: bounds.height)
        let side = max(4, metrics.side)

        // The bar: the same as the Clipboard panel's.
        let barHeight = max(38, metrics.stripHeight)
        let band = metrics.stripLineBand
        let midY = metrics.stripTop + band.top + band.height / 2
        let barBottom = metrics.stripTop + barHeight
        let pillHeight = min(28, max(24, barHeight - 10))
        backButton.frame = CGRect(x: column.minX + side - 2, y: midY - barHeight / 2, width: 38, height: barHeight)
        let doneWidth = ceil(doneButton.sizeThatFits(CGSize(width: 160, height: pillHeight)).width)
        doneButton.frame = CGRect(x: column.maxX - side - doneWidth, y: midY - pillHeight / 2, width: doneWidth, height: pillHeight)
        doneButton.layer.cornerRadius = pillHeight / 2
        let titleWidth = ceil(titleLabel.intrinsicContentSize.width)
        titleLabel.frame = CGRect(x: backButton.frame.maxX + 2, y: midY - 12, width: titleWidth, height: 24)
        let pillRoom = max(0, doneButton.frame.minX - titleLabel.frame.maxX - 20)
        let pillWidth = min(pillRoom, ceil(statusLabel.intrinsicContentSize.width) + 20)
        statusPill.frame = CGRect(x: doneButton.frame.minX - 8 - pillWidth, y: midY - pillHeight / 2, width: pillWidth, height: pillHeight)
        statusPill.layer.cornerRadius = pillHeight / 2
        statusLabel.frame = statusPill.bounds.insetBy(dx: 10, dy: 0)
        let hairline = 1 / max(1, traitCollection.displayScale)
        topSeparator.frame = CGRect(x: column.minX + side, y: barBottom - hairline, width: max(0, width - 2 * side), height: hairline)

        // Three rows: a cursor pad three keys wide, and two columns of keys beside it.
        let gap: CGFloat = 6
        let groupGap: CGFloat = width > 500 ? 20 : 12
        let top = barBottom + 6
        let bottom = bounds.height - max(6, metrics.keysBottom)
        let rowHeight = max(0, (bottom - top - 2 * gap) / 3)
        let keysWidth = max(0, width - 2 * side - groupGap)
        let padKey = max(0, (keysWidth * 0.6 - 2 * gap) / 3)
        let sideKey = max(0, (keysWidth * 0.4 - gap) / 2)
        func place(_ key: TextEditingKey, x: CGFloat, row: Int, width: CGFloat, rows: Int = 1) {
            key.frame = CGRect(
                x: x,
                y: top + CGFloat(row) * (rowHeight + gap),
                width: width,
                height: CGFloat(rows) * rowHeight + CGFloat(rows - 1) * gap
            )
            key.layer.cornerRadius = metrics.cornerRadius
        }
        let pad = (0..<3).map { column.minX + side + CGFloat($0) * (padKey + gap) }
        place(lineStartKey, x: pad[0], row: 0, width: padKey)
        place(upKey, x: pad[1], row: 0, width: padKey)
        place(lineEndKey, x: pad[2], row: 0, width: padKey)
        place(leftKey, x: pad[0], row: 1, width: padKey, rows: 2)
        place(selectKey, x: pad[1], row: 1, width: padKey)
        place(rightKey, x: pad[2], row: 1, width: padKey, rows: 2)
        place(downKey, x: pad[1], row: 2, width: padKey)
        let first = column.maxX - side - 2 * sideKey - gap
        let second = column.maxX - side - sideKey
        place(selectAllKey, x: first, row: 0, width: sideKey)
        place(cutKey, x: second, row: 0, width: sideKey)
        place(copyKey, x: first, row: 1, width: sideKey)
        place(pasteKey, x: second, row: 1, width: sideKey)
        place(backspaceKey, x: first, row: 2, width: sideKey)
        place(returnKey, x: second, row: 2, width: sideKey)
    }
}

/// One key of the Text editing panel: a symbol, a title, or the one over the other.
@MainActor
final class TextEditingKey: UIControl {
    let action: TextEditingAction
    /// The key went down, then, for one that repeats, is still held this long; false ends that.
    var onPress: ((TextEditingAction, TimeInterval) -> Bool)?
    var palette = FullKeyboardPalette(isDark: false) { didSet { refresh() } }
    /// Drawn in the action colour: Select while it's on, a return key that sends.
    var isLit = false { didSet { if isLit != oldValue { refresh() } } }
    var symbol: String? { didSet { if symbol != oldValue { refreshSymbol() } } }

    private let icon = UIImageView()
    private let title = UILabel()
    private var holdTimer: Timer?
    private var heldSince: TimeInterval = 0

    init(_ action: TextEditingAction, symbol: String? = nil, title text: String? = nil, label: String) {
        self.action = action
        self.symbol = symbol
        super.init(frame: .zero)
        layer.cornerCurve = .continuous
        isAccessibilityElement = true
        accessibilityTraits = .button
        accessibilityLabel = label
        icon.contentMode = .center
        title.text = text
        title.font = .systemFont(ofSize: 12, weight: .medium)
        title.textAlignment = .center
        title.adjustsFontSizeToFitWidth = true
        title.minimumScaleFactor = 0.7
        addSubview(icon)
        addSubview(title)
        addTarget(self, action: #selector(pressed), for: .touchDown)
        addTarget(self, action: #selector(lifted), for: [.touchUpInside, .touchUpOutside, .touchCancel, .touchDragExit])
        refreshSymbol()
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) { fatalError() }

    override var isHighlighted: Bool { didSet { if isHighlighted != oldValue { refresh() } } }
    override var isEnabled: Bool { didSet { if isEnabled != oldValue { refresh() } } }

    private func refreshSymbol() {
        let size: CGFloat = title.text == nil ? 18 : 15
        icon.image = symbol.flatMap {
            UIImage(systemName: $0, withConfiguration: UIImage.SymbolConfiguration(pointSize: size, weight: .medium))
        }
        setNeedsLayout()
    }

    private func refresh() {
        backgroundColor = isLit
            ? (isHighlighted ? palette.actionPressedFill : palette.actionFill)
            : (isHighlighted ? palette.keyPressedFill : palette.keyFill)
        let ink: UIColor = isLit ? .white : palette.keyText
        icon.tintColor = ink
        title.textColor = ink
        icon.alpha = isEnabled ? 1 : 0.3
        title.alpha = isEnabled ? 1 : 0.3
        accessibilityTraits = isEnabled ? .button : [.button, .notEnabled]
        if action == .toggleSelect, isLit { accessibilityTraits.insert(.selected) }
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        let text = CGRect(x: 4, y: 0, width: max(0, bounds.width - 8), height: 16)
        guard title.text != nil else {
            icon.frame = bounds
            return
        }
        // A short key (a turned iPhone) has room for its name only.
        guard symbol != nil, bounds.height >= 42 else {
            icon.isHidden = true
            title.frame = text.offsetBy(dx: 0, dy: bounds.midY - 8)
            return
        }
        icon.isHidden = false
        icon.frame = CGRect(x: 0, y: bounds.midY - 20, width: bounds.width, height: 22)
        title.frame = text.offsetBy(dx: 0, dy: bounds.midY + 3)
    }

    @objc private func pressed() {
        endHold()
        guard onPress?(action, 0) == true, action.repeats else { return }
        heldSince = CACurrentMediaTime()
        let timer = Timer(timeInterval: FullKeyboardEngine.repeatInterval, repeats: true) { [weak self] _ in
            MainActor.assumeIsolated {
                guard let self else { return }
                let held = CACurrentMediaTime() - self.heldSince
                guard held >= FullKeyboardEngine.repeatDelay else { return }
                if self.onPress?(self.action, held) != true { self.endHold() }
            }
        }
        RunLoop.main.add(timer, forMode: .common)
        holdTimer = timer
    }

    @objc private func lifted() {
        endHold()
    }

    func endHold() {
        holdTimer?.invalidate()
        holdTimer = nil
    }

    override func accessibilityActivate() -> Bool {
        guard isEnabled else { return false }
        _ = onPress?(action, 0)
        return true
    }
}
