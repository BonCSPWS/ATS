package ru.cdr.office;

enum OfficeColor {
    BACKDROP(0x9c160e0a, 0xbc100b09),
    PAPER_TOP(0xfffaefd9, 0xff322720), PAPER_BOTTOM(0xfff0e2c8, 0xff251d19),
    CARD(0xfffbefd9, 0xff3a2f28), CARD_HOVER(0xfffff4df, 0xff49382d),
    INK(0xff34241a, 0xfff7e8d2), MUTED(0xff6e5038, 0xffd8c0a3), ERROR(0xff862d20, 0xffffad9f),
    PANEL_BORDER(0xffd5bd98, 0xff735943), RULE(0xffd3bc97, 0xff745940), HEADING_RULE(0xffceb489, 0xff886747),
    ROW_BORDER(0xffdcc6a4, 0xff604b3d), ROW_FOCUS(0xffbd925e, 0xffc19b61),
    SLOT(0xffead6b2, 0xff503e30), SLOT_BORDER(0xffc8a772, 0xff8c6b4c),
    FIELD(0xfff6ead3, 0xff2a211c), FIELD_FOCUS(0xfffff8e9, 0xff382a21),
    FIELD_BORDER(0xffcbb38e, 0xff8d6a4b), FIELD_ACTIVE_BORDER(0xff966737, 0xffd7ae77),
    SCROLL_TRACK(0xffcfac7e, 0xff543e2e), SCROLL_THUMB(0xff8f6137, 0xffb48955),
    TILE_TOP_HOVER(0xfffff6e2, 0xff503c2f), TILE_BOTTOM(0xffe7d2ab, 0xff30251f),
    TILE_BOTTOM_HOVER(0xffeed9af, 0xff423127), TILE_BORDER(0xffab8356, 0xff98764f),
    TILE_FOCUS(0xff8c5d32, 0xffd4aa72), TILE_INSET(0xffd0ac76, 0xff66503a),
    TILE_INSET_HOVER(0xffc49559, 0xff9d7951), TILE_ICON(0xffe1c393, 0xff53402f),
    TILE_ICON_BORDER(0xffb59465, 0xff8a6847),
    TAB(0xffecdbbb, 0xff3d2e25), TAB_HOVER(0xfff5dfb9, 0xff533d2e), TAB_BORDER(0xffc7aa80, 0xff856648),
    BUTTON(0xffefdfbf, 0xff48362b), BUTTON_HOVER(0xfff9ebce, 0xff634936),
    BUTTON_OFF(0xffe1d4bb, 0xff332a24), BUTTON_BORDER(0xffc2a477, 0xff8f6c4a),
    BADGE_NEUTRAL(0xffeadac0, 0xff504034), BADGE_NEUTRAL_INK(0xff614732, 0xfff1d9bb),
    BADGE_POSITIVE(0xffe2e8cc, 0xff364432), BADGE_POSITIVE_INK(0xff405532, 0xffd4e5bb),
    BADGE_WAITING(0xfff0dfb8, 0xff59442d), BADGE_WAITING_INK(0xff745028, 0xffffe0aa),
    CHART_VISITS(0xff517573, 0xff81b5ad), CHART_DEALS(0xff9a5c2c, 0xffd7ae77),
    LESSON(0xfffcf0d7, 0xff382b22), LESSON_INK(0xff382719, 0xfff7e8d2), LESSON_RULE(0xffdebf88, 0xff8b6746);

    private final int light;
    private final int dark;

    OfficeColor(int light, int dark) {
        this.light = light;
        this.dark = dark;
    }

    int forTheme(boolean darkTheme) {
        return darkTheme ? dark : light;
    }
}
