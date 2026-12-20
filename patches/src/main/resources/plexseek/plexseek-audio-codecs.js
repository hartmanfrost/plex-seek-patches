/*
 * Plex Seek Patches, "Audio codec priority": adds an "Audio codecs" row right below Passthrough in
 * Plex's audio settings. The row opens the codec editor (plexseek-audio://codecs).
 *
 * The extension runs this once, right after the main bundle. The patch replaces the placeholders in
 * the R(...) calls with Metro module ids of that bundle: G exports settingsGroups, D the setting
 * definitions, R is react-native (Linking, I18nManager), O has suppressOverlayClose().
 *
 * ES5 and ASCII only (other characters are written as \u escapes). Every check fails quietly, so a
 * bundle that does not look as expected keeps its settings unchanged.
 */
(function () {
  try {
    var R = typeof __r === 'function' ? __r : null;
    if (!R) return;
    var G = R(@G@), D = R(@D@);
    var g = G && G.settingsGroups, va = g && g['video-audio'], s = va && va.settings, d = D && D['default'];
    if (!s || typeof s.splice !== 'function' || !d || !d.passthrough || d.passthrough.type !== 'select' ||
        d.plexseekAudioCodecs) return;
    var at = -1;
    for (var i = 0; i < s.length; i++) {
      if (s[i] && s[i].key === 'passthrough') { at = i; break; }
    }
    if (at < 0) return;

    // No options, useOptions or detailsComponent: any of them makes the row navigate instead of
    // calling onPress.
    var def = {
      type: 'action',
      title: function (t) {
        // The device locale: Plex's own (t.locale) falls back to English, it has no Russian.
        var l = null;
        try {
          var i18n = R(@R@).I18nManager, c = i18n && typeof i18n.getConstants === 'function' && i18n.getConstants();
          l = c && c.localeIdentifier;
        } catch (e) {}
        if (typeof l !== 'string') l = t && t.locale;
        return (typeof l === 'string' && l.indexOf('ru') === 0)
          ? '\u0410\u0443\u0434\u0438\u043e\u043a\u043e\u0434\u0435\u043a\u0438'
          : 'Audio codecs';
      },
      onPress: function () {
        // As Plex does before it opens another app: keep its overlay from closing behind us.
        try {
          var o = R(@O@);
          if (o && typeof o.suppressOverlayClose === 'function') o.suppressOverlayClose();
        } catch (e) {}
        try {
          var p = R(@R@).Linking.openURL('plexseek-audio://codecs');
          if (p && typeof p['catch'] === 'function') p['catch'](function () {});
        } catch (e) {}
      }
    };
    d.plexseekAudioCodecs = def;
    s.splice(at + 1, 0, { key: 'plexseekAudioCodecs', type: def.type, title: def.title, onPress: def.onPress });
  } catch (e) {}
})();
