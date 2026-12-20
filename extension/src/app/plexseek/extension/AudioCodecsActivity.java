package app.plexseek.extension;

import android.app.Activity;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import app.plexseek.extension.AudioCodecRewriter.Config;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The editor of the audio codec list, for a TV remote.
 *
 * Opened from the row the patch adds to Plex's audio settings (plexseek-audio://codecs) or from
 * the launcher. The UI is built in code from framework widgets, so the activity needs no
 * resources of its own; every control is a Button, which the device theme gives a focus
 * highlight. Every change is saved at once and applies from the next playback. Back returns to
 * Plex.
 */
public final class AudioCodecsActivity extends Activity {
    private static final String UP = "\u25B2";
    private static final String DOWN = "\u25BC";
    private static final String DOT = " \u00B7 ";
    private static final String ARROW = " \u2192 ";

    private SharedPreferences prefs;
    private Config config;
    private boolean ru;
    private float density;
    private String message;

    private Button master;
    private TextView status;
    private final List<Button> names = new ArrayList<Button>();
    private final List<Button> ups = new ArrayList<Button>();
    private final List<Button> downs = new ArrayList<Button>();
    private TextView diagnostics;
    private Button allowButton;
    private Button rowButton;
    private TextView rowNote;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ru = Locale.getDefault().toString().toLowerCase(Locale.ROOT).startsWith("ru");
        density = getResources().getDisplayMetrics().density;
        prefs = AudioCodecs.prefs(this);
        if (prefs == null) {
            finish();
            return;
        }
        config = AudioCodecs.config(prefs);
        setContentView(buildUi());
        refresh();
        master.requestFocus();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (prefs == null) return;
        config = AudioCodecs.config(prefs);
        refresh();
    }

    // ---- Layout. ----

    private View buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        // Android TV overscan margins: 48dp left and right, 27dp top and bottom.
        root.setPadding(dp(48), dp(27), dp(48), dp(27));
        scroll.addView(root, new ScrollView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView title = text(t("Plex audio codecs", "Аудиокодеки Plex"), 24);
        root.addView(title);
        root.addView(text(t(
                "Plex asks the server for audio in the codecs of this list. The server transcodes to the first "
                        + "codec that is on, that Plex offered and that it can encode to; other codecs that are on "
                        + "can be copied unchanged.",
                "Plex просит у сервера звук в кодеках из этого списка. Сервер перекодирует в первый кодек, "
                        + "который включён, предложен Plex и в который он умеет кодировать; остальные включённые "
                        + "кодеки он может копировать без изменений."), 15));

        master = button(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                toggleActive();
            }
        });
        root.addView(master, fullWidth());

        status = text("", 16);
        root.addView(status);

        for (int i = 0; i < AudioCodecRewriter.KNOWN.size(); i++) {
            final int index = i;
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            Button name = button(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    toggleCodec(index);
                }
            });
            name.setGravity(Gravity.CENTER_VERTICAL | Gravity.LEFT);
            Button up = button(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    move(index, -1);
                }
            });
            up.setText(UP);
            Button down = button(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    move(index, 1);
                }
            });
            down.setText(DOWN);
            row.addView(name, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            row.addView(up, new LinearLayout.LayoutParams(dp(80), ViewGroup.LayoutParams.WRAP_CONTENT));
            row.addView(down, new LinearLayout.LayoutParams(dp(80), ViewGroup.LayoutParams.WRAP_CONTENT));
            names.add(name);
            ups.add(up);
            downs.add(down);
            root.addView(row, fullWidth());
        }

        root.addView(text(helpText(), 15));

        diagnostics = text("", 13);
        root.addView(diagnostics);

        allowButton = button(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                toggleAllowUnoffered();
            }
        });
        root.addView(allowButton, fullWidth());
        root.addView(text(t(
                "Advanced. Plex leaves out codecs this device cannot play; sending them anyway can break playback.",
                "Для опытных. Plex не предлагает кодеки, которые это устройство не воспроизводит; если отправить "
                        + "их всё равно, воспроизведение может сломаться."), 14));

        rowButton = button(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                toggleSettingsRow();
            }
        });
        rowNote = text("", 14);
        if (AudioCodecs.settingsRowBuilt()) {
            root.addView(rowButton, fullWidth());
            root.addView(rowNote);
        }

        Button reset = button(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                resetToDefaults();
            }
        });
        reset.setText(t("Reset to defaults", "Сбросить настройки"));
        root.addView(reset, fullWidth());
        return scroll;
    }

    // ---- Actions. Each one saves at once. ----

    private void toggleActive() {
        if (!config.active && !config.isValid()) {
            refuse();
            return;
        }
        config = config.withActive(!config.active);
        AudioCodecs.save(prefs, config);
        message = null;
        refresh();
    }

    private void toggleCodec(int index) {
        String codec = config.codecs().get(index);
        if (config.isOn(codec) && AudioCodecRewriter.ENCODABLE.contains(codec) && config.encodableOnCount() <= 1) {
            refuse();
            return;
        }
        config = config.withToggled(codec);
        AudioCodecs.save(prefs, config);
        message = null;
        refresh();
    }

    private void move(int index, int delta) {
        int to = index + delta;
        // The end buttons stay focusable and do nothing.
        if (to < 0 || to >= names.size()) return;
        config = config.withMoved(index, to);
        AudioCodecs.save(prefs, config);
        message = null;
        refresh();
        // Keep the focus on the same button of the moved codec, so repeated presses keep moving it.
        (delta < 0 ? ups : downs).get(to).requestFocus();
    }

    private void toggleAllowUnoffered() {
        config = config.withAllowUnoffered(!config.allowUnoffered);
        AudioCodecs.save(prefs, config);
        message = null;
        refresh();
        if (config.allowUnoffered) {
            toast(t("Codecs Plex did not offer are sent too. Playback may fail.",
                    "Кодеки, которые Plex не предлагал, тоже отправляются. Воспроизведение может не работать."));
        }
    }

    private void toggleSettingsRow() {
        boolean enabled = AudioCodecs.settingsRowEnabled(prefs);
        boolean stopped = AudioCodecs.rowStrikes(prefs) >= AudioCodecs.MAX_ROW_STRIKES;
        // A stopped row is armed again rather than switched off.
        AudioCodecs.setSettingsRow(prefs, !enabled || stopped);
        message = null;
        refresh();
    }

    private void resetToDefaults() {
        AudioCodecs.reset(prefs);
        config = AudioCodecs.config(prefs);
        message = null;
        refresh();
        toast(t("Defaults restored.", "Настройки сброшены."));
    }

    private void refuse() {
        message = t("At least one codec the server can encode to has to stay on.",
                "Хотя бы один кодек, в который сервер умеет кодировать, должен остаться включённым.");
        refresh();
        toast(message);
    }

    // ---- Rendering. ----

    private void refresh() {
        String last = AudioCodecs.lastLine(prefs);
        List<String> offered = AudioCodecs.offeredIn(last);
        // Only a list that is on picks the codec; while it is off the server uses its own ranking.
        String target = config.active ? transcodeTarget(offered) : null;

        master.setText(t("Use this list: ", "Использовать этот список: ") + onOff(config.active));
        List<String> codecs = config.codecs();
        for (int i = 0; i < names.size() && i < codecs.size(); i++) {
            names.get(i).setText(rowText(i, codecs.get(i), offered, target));
        }
        status.setText(statusText(last));
        diagnostics.setText(diagnosticsText());
        allowButton.setText(t("Allow codecs Plex does not offer: ", "Разрешить кодеки, которые Plex не предлагает: ")
                + onOff(config.allowUnoffered));

        boolean rowEnabled = AudioCodecs.settingsRowEnabled(prefs);
        int strikes = AudioCodecs.rowStrikes(prefs);
        boolean stopped = rowEnabled && strikes >= AudioCodecs.MAX_ROW_STRIKES;
        rowButton.setText(t("Show entry in Plex settings: ", "Показывать пункт в настройках Plex: ")
                + (stopped ? t("STOPPED, press to retry", "ОСТАНОВЛЕН, нажмите, чтобы повторить") : onOff(rowEnabled)));
        rowNote.setText(stopped
                ? t("The last " + strikes + " starts with the entry did not last 30 seconds, so it is not loaded.",
                "Последние " + strikes + " запуска с этим пунктом не продержались 30 секунд, поэтому он не загружается.")
                : t("Settings \u2192 Video & Audio, below Passthrough. Applies from the next start of Plex.",
                // Plex has no Russian, so its menus keep their English names.
                "Settings \u2192 Video & Audio, под пунктом Passthrough. Действует со следующего запуска Plex."));
    }

    /** The codec the server would transcode to with this list, judged by what Plex offered last. */
    private String transcodeTarget(List<String> offered) {
        for (String codec : config.onList()) {
            if (!config.allowUnoffered && offered != null && !offered.contains(codec)) continue;
            if (AudioCodecRewriter.ENCODABLE.contains(codec)) return codec;
        }
        return null;
    }

    private String rowText(int index, String codec, List<String> offered, String target) {
        StringBuilder sb = new StringBuilder();
        sb.append(index + 1).append(". ").append(label(codec)).append(DOT).append(onOff(config.isOn(codec)));
        if (codec.equals(target)) sb.append(DOT).append(t("transcode target", "цель перекодирования"));
        if (AudioCodecRewriter.COPY_ONLY.contains(codec)) sb.append(DOT).append(t("copy only", "только копирование"));
        if (!config.allowUnoffered && offered != null && !offered.contains(codec)) {
            sb.append(DOT).append(t("not offered by Plex last time", "Plex в прошлый раз не предлагал"));
        }
        return sb.toString();
    }

    private String statusText(String last) {
        StringBuilder sb = new StringBuilder();
        if (message != null) sb.append(message).append('\n');
        if (!config.active) {
            sb.append(t("Off: Plex sends its own list, as without the patch.",
                    "Выключено: Plex отправляет свой список, как без патча.")).append('\n');
        }
        List<String> offered = AudioCodecs.offeredIn(last);
        if (last == null) {
            sb.append(t("No transcode request seen yet.", "Запросов на перекодирование ещё не было."));
        } else if (offered == null) {
            sb.append(t("Last request: ", "Последний запрос: ")).append(last);
        } else {
            sb.append(t("Plex offered: ", "Plex предложил: ")).append(AudioCodecRewriter.join(offered, ","));
            String sent = field(last, " -> sent ");
            String chosen = field(last, "; transcode ");
            if (sent != null && chosen != null) {
                sb.append(ARROW).append(t("sent: ", "отправлено: ")).append(sent)
                        .append(DOT).append(t("transcode: ", "перекодирование: ")).append(shortLabel(chosen));
            } else {
                sb.append(DOT).append(t("not changed", "без изменений"));
            }
        }
        List<String> kinds = new ArrayList<String>();
        for (AudioCodecs.Entry e : AudioCodecs.recent()) {
            if (e.rewritten) kinds.add(e.kind);
        }
        if (!kinds.isEmpty()) {
            sb.append(DOT).append(t("Rewritten: ", "Переписано: ")).append(kinds.size()).append(" (")
                    .append(AudioCodecRewriter.join(kinds, ", "))
                    .append(')');
        }
        sb.append('\n').append(t("Changes apply from the next playback.", "Изменения действуют со следующего воспроизведения."));
        return sb.toString();
    }

    private String diagnosticsText() {
        List<AudioCodecs.Entry> entries = AudioCodecs.recent();
        StringBuilder sb = new StringBuilder(t("Recent requests since Plex started:", "Последние запросы с запуска Plex:"));
        if (entries.isEmpty()) sb.append('\n').append(t("none", "нет"));
        for (int i = entries.size() - 1; i >= 0; i--) {
            AudioCodecs.Entry e = entries.get(i);
            sb.append('\n').append(AudioCodecs.time(e.time)).append("  ").append(e.line);
        }
        return sb.toString();
    }

    private String helpText() {
        return t("\u2022 AC3 carries at most 6 channels: 7.1 is downmixed to 5.1.\n"
                        + "\u2022 E-AC3 turns stereo into 5.1 at 774 kbps.\n"
                        + "\u2022 E-AC3 does not pass through an optical (S/PDIF) link; AC3 does.\n"
                        + "\u2022 MP3 is stereo only.\n"
                        + "\u2022 AAC, Opus, Vorbis and FLAC reach a stereo PCM output as stereo.\n"
                        + "\u2022 A codec that is on, other than the transcode target, is only used to copy the audio "
                        + "unchanged, and only when Plex asks for direct stream audio (directStreamAudio=1).\n"
                        + "\u2022 Direct play is never affected.",
                "\u2022 AC3 \u2014 не больше 6 каналов: 7.1 сводится в 5.1.\n"
                        + "\u2022 E-AC3 делает из стерео 5.1 на 774 кбит/с.\n"
                        + "\u2022 E-AC3 не проходит через оптический (S/PDIF) выход, AC3 проходит.\n"
                        + "\u2022 MP3 \u2014 только стерео.\n"
                        + "\u2022 AAC, Opus, Vorbis и FLAC на стерео-выходе PCM звучат как стерео.\n"
                        + "\u2022 Включённый кодек, кроме цели перекодирования, используется только для копирования "
                        + "звука без изменений, и только когда Plex просит direct stream audio (directStreamAudio=1).\n"
                        + "\u2022 Прямое воспроизведение (direct play) это не затрагивает.");
    }

    /** The text after {@code key} in a diagnostics line, up to the next ';', or null. */
    private static String field(String line, String key) {
        int start = line.indexOf(key);
        if (start < 0) return null;
        start += key.length();
        int end = line.indexOf(';', start);
        return line.substring(start, end < 0 ? line.length() : end).trim();
    }

    private static String label(String codec) {
        if (codec.equals("ac3")) return "AC3 (Dolby Digital)";
        if (codec.equals("eac3")) return "E-AC3 (Dolby Digital Plus)";
        if (codec.equals("dca")) return "DTS";
        if (codec.equals("truehd")) return "TrueHD (Dolby TrueHD)";
        if (codec.equals("opus")) return "Opus";
        if (codec.equals("vorbis")) return "Vorbis";
        return codec.toUpperCase(Locale.ROOT);
    }

    private static String shortLabel(String codec) {
        if (codec.equals("eac3")) return "E-AC3";
        if (codec.equals("dca")) return "DTS";
        if (codec.equals("truehd")) return "TrueHD";
        return codec.toUpperCase(Locale.ROOT);
    }

    // ---- Helpers. ----

    private String onOff(boolean on) {
        return on ? t("ON", "ВКЛ") : t("OFF", "ВЫКЛ");
    }

    private String t(String english, String russian) {
        return ru ? russian : english;
    }

    private Button button(View.OnClickListener listener) {
        Button b = new Button(this);
        b.setAllCaps(false);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        b.setOnClickListener(listener);
        return b;
    }

    private TextView text(String value, int sp) {
        TextView v = new TextView(this);
        v.setText(value);
        v.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        v.setPadding(dp(8), dp(6), dp(8), dp(6));
        return v;
    }

    private LinearLayout.LayoutParams fullWidth() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private int dp(int value) {
        return (int) (value * density + 0.5f);
    }

    private void toast(String text) {
        Toast.makeText(this, text, Toast.LENGTH_LONG).show();
    }
}
