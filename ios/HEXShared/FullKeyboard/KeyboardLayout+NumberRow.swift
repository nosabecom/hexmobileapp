import CoreGraphics

/// Settings › Keyboard › Number row's band, above row 1 on an iPhone and a docked iPad
/// (`KeyboardMetrics.numberRowHeight`).
extension KeyboardLayout {
    /// `KeyboardKey.row` for the band's keys (row 1 is 0, the strip's Hex key -1).
    static let numberRowIndex = -2
    static let numberRowDigits = "1234567890".map(String.init)

    /// Whether this layout has the band: its switch is on and this isn't a floating iPad. Every page
    /// draws keys in it, so the keyboard keeps its height from page to page.
    static func drawsNumberRow(_ metrics: KeyboardMetrics) -> Bool {
        metrics.numberRowHeight > 0
    }

    /// What the band holds on an iPhone's page (a docked iPad's is always 1 to 0, `padRows`): 1 to 0 on the letters and #+= pages, which have no digits
    /// of their own. The 123 page's row 1 is those digits, so its band holds the #+= page's row 1
    /// ([ ] { } # % ^ * + =), as Apple's 13-inch iPad keyboard puts those symbols right under its
    /// number row on its 123 page (iPadOS 27.2 simulator). None of them is on the 123 page already.
    static func numberRowKeys(for layer: KeyboardLayer, language: KeyboardLanguage) -> [String] {
        layer == .numbers ? characterRows(for: .symbols, language: language)[0] : numberRowDigits
    }

    /// Whether a layout's letters carry Samsung's symbols (`KeyboardFlicks.samsungSymbols`):
    /// English letters under the number row, which frees row 1 from Apple's digits.
    static func carriesSymbols(_ metrics: KeyboardMetrics, layer: KeyboardLayer, language: KeyboardLanguage) -> Bool {
        drawsNumberRow(metrics) && layer == .letters && language == .english
    }

    var carriesSymbols: Bool { Self.carriesSymbols(metrics, layer: layer, language: language) }

    /// The symbol a held letter's callout offers beside its accents: the one in its corner,
    /// while the keys show them.
    func heldSymbol(for key: KeyboardKey) -> String? {
        carriesSymbols && flicksHere ? key.flick : nil
    }
}
