package app.ember.browser.ui

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import app.ember.browser.R
import app.ember.browser.Updater

/**
 * Rich "What's new" changelog sheet shown once after an app update and reachable anytime from
 * Settings → Updates (or by tapping the version label at the bottom of Settings).
 */
object Changelog {
    private data class Entry(val icon: Int, val title: String, val desc: String)
    private data class Section(val label: String, val entries: List<Entry>)

    private const val SINCE = "v0.9.15"

    private val sections = listOf(
        Section(
            "NEW",
            listOf(
                Entry(
                    R.drawable.ic_globe,
                    "Smart site-colored bottom strip",
                    "The pill floats edge-to-edge on normal pages and big modals. Only when a compact site bar or chat input sits beneath it does a sleek 60dp strip appear in the site's color.",
                ),
                Entry(
                    R.drawable.ic_phone,
                    "User client switcher",
                    "Pick browser presets or a custom User-Agent with Client Hints, plus more reliable desktop-mode and WhatsApp Web handling.",
                ),
                Entry(
                    R.drawable.ic_extensions,
                    "Extensions (Experimental)",
                    "Added userscript, userstyle (Stylus & @-moz-document), and WebExtension support with a 6-store browser and compatibility ranking — tucked behind a clean \"Not Baked\" toggle until ready.",
                ),
                Entry(
                    R.drawable.ic_reader,
                    "Theme-aware Reader view",
                    "Reader mode now follows your Black, White, or Paper theme with unified serif headings and safer link filtering.",
                ),
                Entry(
                    R.drawable.ic_extensions,
                    "Removed WebExtension packages",
                    "Chrome and Firefox WebExtension support (.xpi/.crx) has been removed; userscripts (.user.js) and userstyles (.user.css) remain. Existing WebExtension files stay on disk inactive.",
                ),
            ),
        ),
        Section(
            "DESIGN & GESTURES",
            listOf(
                Entry(
                    R.drawable.ic_tabs,
                    "One-hand Wallet & Peek",
                    "Smoother pill-to-card stack animation, bottom Saved shelf with empty state, pin guard against accidental swipe-close, and a bottom-anchored Peek bar.",
                ),
                Entry(
                    R.drawable.ic_palette,
                    "Theme & contrast fixes",
                    "Incognito now renders dark purple even in Paper mode, Downloads cards have a dark scrim for legible text, light-theme contrast is stronger, and borders use crisp 1dp strokes.",
                ),
                Entry(
                    R.drawable.ic_sparkles,
                    "Better pill & bottom sheets",
                    "Multi-line SSL & permission prompts queue instead of overwriting each other, HTTP auth uses the OSIRIS sheet, and sheets lift above the keyboard with drag-to-dismiss.",
                ),
                Entry(
                    R.drawable.ic_search,
                    "Upgraded search & lists",
                    "Clear button, keyboard search action, and empty-search states in Bookmarks & History, plus osiris-bookmarks.html export naming and accessibility improvements.",
                ),
            ),
        ),
        Section(
            "PRIVACY & SECURITY",
            listOf(
                Entry(
                    R.drawable.ic_shield,
                    "Stronger Incognito isolation",
                    "Dedicated cookie profile, mode-scoped SSL exceptions, permissions, and extension session storage, with no history or preview leaks.",
                ),
                Entry(
                    R.drawable.ic_lock,
                    "Hardened browsing & updates",
                    "Stricter URL, QR, and custom-search validation; HTTPS and signing-certificate checks in the updater; isolated extension bridges; and safer adblock/DNR rules.",
                ),
                Entry(
                    R.drawable.ic_eye_off,
                    "Smarter web scripts",
                    "Paper mode preserves icon fonts, background media spoofing only activates while playing, and focus handling only applies during keyboard resizes.",
                ),
            ),
        ),
        Section(
            "STABILITY & SIZE",
            listOf(
                Entry(
                    R.drawable.ic_download,
                    "Reliable downloads & media",
                    "Safer Android 12–15 background media lifecycle, bounded memory readers to avoid OOM spikes, and cleaner failed-download handling.",
                ),
                Entry(
                    R.drawable.ic_check,
                    "Crash fixes & lighter APK",
                    "Hardened Rust adblock JNI, WAL-safe database transactions, memory-bounded thumbnails, smoother FunkyText outlines, and ~876 KB smaller APK after removing duplicate Inter.ttf.",
                ),
            ),
        ),
    )

    fun show(act: Activity, version: String = Updater.installedVersion(act), onClose: () -> Unit = {}) {
        val col = Kit.Colors(act)
        val sky = Kit.sky()
        val s = Sheet(act, "What's new", "OSIRIS $version · changes since $SINCE")

        // Hero summary banner
        val hero = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf((sky[0] and 0x00FFFFFF) or 0x24000000, (sky[1] and 0x00FFFFFF) or 0x18000000),
            ).apply {
                cornerRadius = act.dp(20f)
                setStroke(act.dp(1f).toInt().coerceAtLeast(1), (sky[1] and 0x00FFFFFF) or 0x3D000000)
            }
            setPadding(act.dp(16f).toInt(), act.dp(14f).toInt(), act.dp(16f).toInt(), act.dp(14f).toInt())
        }
        val badges = LinearLayout(act).apply { gravity = Gravity.CENTER_VERTICAL }
        val verPill = Kit.text(act, "v$version", 11f, Color.WHITE, Kit.FUNKY).apply {
            background = GradientDrawable(GradientDrawable.Orientation.TL_BR, sky).apply { cornerRadius = act.dp(10f) }
            setPadding(act.dp(9f).toInt(), act.dp(3f).toInt(), act.dp(9f).toInt(), act.dp(3f).toInt())
        }
        if (Kit.luminance(sky[1]) > 0.65) verPill.setTextColor(0xFF111113.toInt())
        badges.addView(verPill)
        badges.addView(
            Kit.text(act, "Major update · 32+ commits", 12f, col.soft, Kit.MEDIUM).apply {
                setPadding(act.dp(10f).toInt(), 0, 0, 0)
            },
        )
        hero.addView(badges)
        hero.addView(
            Kit.text(act, "Faster, safer, cleaner — across browsing, gestures, privacy, and themes.", 13.5f, col.ink, Kit.MEDIUM, lines = 2).apply {
                setLineSpacing(act.dp(2f), 1f)
            },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = act.dp(9f).toInt() },
        )
        s.add(hero, LinearLayout.LayoutParams(-1, -2).apply {
            setMargins(act.dp(12f).toInt(), act.dp(2f).toInt(), act.dp(12f).toInt(), act.dp(6f).toInt())
        })

        // Categorized sections
        val totalEntries = sections.sumOf { it.entries.size }
        var idx = 0
        sections.forEach { sec ->
            val header = LinearLayout(act).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(act.dp(16f).toInt(), act.dp(14f).toInt(), act.dp(16f).toInt(), act.dp(6f).toInt())
            }
            header.addView(
                Kit.text(act, sec.label, 10.5f, col.soft, Kit.FUNKY).apply { letterSpacing = 0.14f },
                LinearLayout.LayoutParams(0, -2, 1f),
            )
            header.addView(Kit.text(act, "${sec.entries.size}", 11f, col.soft, Kit.BOLD))
            s.add(header)

            val card = LinearLayout(act).apply {
                orientation = LinearLayout.VERTICAL
                background = rounded(col.raised, act.dp(20f))
                setPadding(act.dp(4f).toInt(), act.dp(4f).toInt(), act.dp(4f).toInt(), act.dp(4f).toInt())
            }
            sec.entries.forEachIndexed { j, e ->
                if (j > 0) {
                    card.addView(
                        View(act).apply { setBackgroundColor(col.line) },
                        LinearLayout.LayoutParams(-1, act.dp(1f).toInt().coerceAtLeast(1)).apply {
                            marginStart = act.dp(64f).toInt(); marginEnd = act.dp(14f).toInt()
                        },
                    )
                }
                val row = LinearLayout(act).apply {
                    gravity = Gravity.TOP
                    setPadding(act.dp(12f).toInt(), act.dp(11f).toInt(), act.dp(14f).toInt(), act.dp(11f).toInt())
                }
                val k = idx++ / (totalEntries - 1f).coerceAtLeast(1f)
                val c1 = Color.HSVToColor(FloatArray(3).also {
                    Color.colorToHSV(sky[0], it)
                    it[0] = (it[0] + k * 55f) % 360f
                })
                val iconFg = if (Kit.luminance(sky[1]) > 0.65) 0xFF111113.toInt() else Color.WHITE
                val tile = Kit.tile(act, e.icon, 0, 38f, 12f, fg = iconFg).apply {
                    background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(c1, sky[1])).apply {
                        cornerRadius = act.dp(12f)
                    }
                }
                row.addView(tile, LinearLayout.LayoutParams(act.dp(38f).toInt(), act.dp(38f).toInt()).apply {
                    topMargin = act.dp(1f).toInt()
                })
                val texts = LinearLayout(act).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(act.dp(13f).toInt(), 0, 0, 0)
                }
                texts.addView(Kit.text(act, e.title, 14.5f, col.ink, Kit.FUNKY, lines = 2))
                texts.addView(
                    Kit.text(act, e.desc, 12.5f, col.soft, Kit.REGULAR, lines = 6).apply {
                        setLineSpacing(act.dp(2f), 1f)
                    },
                    LinearLayout.LayoutParams(-1, -2).apply { topMargin = act.dp(3f).toInt() },
                )
                row.addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
                card.addView(row)
            }
            s.add(card, LinearLayout.LayoutParams(-1, -2).apply {
                marginStart = act.dp(12f).toInt(); marginEnd = act.dp(12f).toInt()
            })
        }

        s.option("View releases on GitHub", "Full commit history and older versions", R.drawable.ic_external) {
            runCatching {
                act.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/${Updater.REPO}/releases")))
            }
        }
        s.buttons(null, "Let's go") {}
        s.onClose(onClose)
        s.show()
    }
}
