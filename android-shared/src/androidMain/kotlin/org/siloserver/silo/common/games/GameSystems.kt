package org.siloserver.silo.common.games

import com.swordfish.libretrodroid.Variable

/**
 * Silo+ Games: the consoles Silo+ can emulate. Nothing is built in: each
 * console's emulator (a libretro core, the same ones RetroArch uses) is
 * downloaded from libretro's build server when the viewer installs it.
 */
data class GameSystem(
    val id: String,
    val name: String,
    /** Short label for cards. */
    val short: String,
    /** libretro core name, e.g. "snes9x" (file snes9x_libretro_android.so). */
    val core: String,
    /** Who made the emulator, shown in the system store. */
    val coreLabel: String,
    /** File extensions this console's games use (lower case, no dot). */
    val extensions: Set<String>,
    /** libretro-thumbnails repository for box art. */
    val thumbs: String,
    /** Card colour (ARGB). */
    val color: Int,
    /** Which on-screen controller layout to show on touch screens. */
    val pad: PadLayout,
    /** BIOS files the viewer may import (none are required). */
    val bios: List<Bios> = emptyList(),
    /** Core options set when a game starts. */
    val options: List<Pair<String, String>> = emptyList(),
    /** Roughly how big the emulator download is, for the store. */
    val sizeMb: Int,
) {
    val coreFile get() = "${core}_libretro_android.so"
    fun variables(): Array<Variable> = options.map { Variable(it.first, it.second) }.toTypedArray()
}

/** A BIOS file a console's emulator can use, with its expected name. */
data class Bios(val file: String, val label: String)

enum class PadLayout { NES, SNES, GB, GBA, GENESIS, SMS, PSX, N64, NDS, ARCADE, ATARI, PCE }

object GameSystems {

    val all: List<GameSystem> = listOf(
        GameSystem(
            "nes", "Nintendo (NES / Famicom)", "NES", "fceumm", "FCEUmm",
            setOf("nes", "fds", "unf", "unif"),
            "Nintendo_-_Nintendo_Entertainment_System", 0xFFC0392B.toInt(), PadLayout.NES, sizeMb = 2,
        ),
        GameSystem(
            "snes", "Super Nintendo (SNES)", "SNES", "snes9x", "Snes9x",
            setOf("sfc", "smc", "fig", "swc", "bs"),
            "Nintendo_-_Super_Nintendo_Entertainment_System", 0xFF6C5CE7.toInt(), PadLayout.SNES, sizeMb = 3,
        ),
        GameSystem(
            "gb", "Game Boy / Game Boy Color", "GB", "gambatte", "Gambatte",
            setOf("gb", "gbc", "dmg", "cgb"),
            "Nintendo_-_Game_Boy_Color", 0xFF27AE60.toInt(), PadLayout.GB, sizeMb = 1,
        ),
        GameSystem(
            "gba", "Game Boy Advance", "GBA", "mgba", "mGBA",
            setOf("gba", "agb"),
            "Nintendo_-_Game_Boy_Advance", 0xFF8E44AD.toInt(), PadLayout.GBA,
            bios = listOf(Bios("gba_bios.bin", "GBA BIOS (optional, mGBA has its own)")), sizeMb = 3,
        ),
        GameSystem(
            "md", "Sega Mega Drive / Genesis", "MD", "genesis_plus_gx", "Genesis Plus GX",
            setOf("md", "gen", "smd", "68k", "sgd"),
            "Sega_-_Mega_Drive_-_Genesis", 0xFF2C3E50.toInt(), PadLayout.GENESIS, sizeMb = 3,
        ),
        GameSystem(
            "sms", "Sega Master System", "SMS", "genesis_plus_gx", "Genesis Plus GX",
            setOf("sms", "sg"),
            "Sega_-_Master_System_-_Mark_III", 0xFF2980B9.toInt(), PadLayout.SMS, sizeMb = 3,
        ),
        GameSystem(
            "gg", "Sega Game Gear", "GG", "genesis_plus_gx", "Genesis Plus GX",
            setOf("gg"),
            "Sega_-_Game_Gear", 0xFF16A085.toInt(), PadLayout.SMS, sizeMb = 3,
        ),
        GameSystem(
            "psx", "Sony PlayStation", "PS1", "pcsx_rearmed", "PCSX ReARMed",
            setOf("cue", "chd", "pbp", "m3u", "ccd", "toc", "exe"),
            "Sony_-_PlayStation", 0xFF7F8C8D.toInt(), PadLayout.PSX,
            bios = listOf(
                Bios("scph5501.bin", "PS1 BIOS, US (SCPH-5501)"),
                Bios("scph5502.bin", "PS1 BIOS, Europe (SCPH-5502)"),
                Bios("scph5500.bin", "PS1 BIOS, Japan (SCPH-5500)"),
            ),
            sizeMb = 2,
        ),
        GameSystem(
            "n64", "Nintendo 64", "N64", "mupen64plus_next_gles3", "Mupen64Plus-Next",
            setOf("n64", "z64", "v64", "ndd"),
            "Nintendo_-_Nintendo_64", 0xFFE67E22.toInt(), PadLayout.N64,
            options = listOf("mupen64plus-43screensize" to "640x480"), sizeMb = 9,
        ),
        GameSystem(
            "nds", "Nintendo DS", "DS", "desmume", "DeSmuME",
            setOf("nds", "dsi"),
            "Nintendo_-_Nintendo_DS", 0xFF95A5A6.toInt(), PadLayout.NDS,
            options = listOf("desmume_pointer_type" to "touch"), sizeMb = 6,
        ),
        GameSystem(
            "arcade", "Arcade (FinalBurn Neo)", "Arcade", "fbneo", "FinalBurn Neo",
            setOf("zip", "7z"),
            "FBNeo_-_Arcade_Games", 0xFFD35400.toInt(), PadLayout.ARCADE, sizeMb = 30,
        ),
        GameSystem(
            "a2600", "Atari 2600", "2600", "stella", "Stella",
            setOf("a26"),
            "Atari_-_2600", 0xFF795548.toInt(), PadLayout.ATARI, sizeMb = 3,
        ),
        GameSystem(
            "pce", "PC Engine / TurboGrafx-16", "PCE", "mednafen_pce_fast", "Beetle PCE Fast",
            setOf("pce", "sgx"),
            "NEC_-_PC_Engine_-_TurboGrafx_16", 0xFFE84393.toInt(), PadLayout.PCE, sizeMb = 2,
        ),
        GameSystem(
            "lynx", "Atari Lynx", "Lynx", "handy", "Handy",
            setOf("lnx"),
            "Atari_-_Lynx", 0xFF607D8B.toInt(), PadLayout.GB, sizeMb = 1,
        ),
        GameSystem(
            "ws", "WonderSwan / Color", "WS", "mednafen_wswan", "Beetle WonderSwan",
            setOf("ws", "wsc"),
            "Bandai_-_WonderSwan_Color", 0xFF00B894.toInt(), PadLayout.GB, sizeMb = 1,
        ),
    )

    fun byId(id: String): GameSystem? = all.firstOrNull { it.id == id }

    /**
     * The console a file belongs to, from its extension. Zips are looked
     * inside first ([zipInner]): a zipped SNES game is a SNES game, and only a
     * zip with no known file inside is treated as an arcade set.
     */
    fun forFile(name: String, zipInner: List<String> = emptyList()): GameSystem? {
        val ext = name.substringAfterLast('.', "").lowercase()
        if (ext == "zip" || ext == "7z") {
            for (inner in zipInner) {
                val e = inner.substringAfterLast('.', "").lowercase()
                all.firstOrNull { it.id != "arcade" && e in it.extensions }?.let { return it }
            }
            return byId("arcade")
        }
        // A .bin or .iso on its own is most likely a PlayStation disc.
        if (ext == "bin" || ext == "iso" || ext == "img") return byId("psx")
        return all.firstOrNull { ext in it.extensions }
    }

    /** Files that belong next to a game but aren't games themselves (disc tracks). */
    fun isCompanion(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase()
        return ext == "bin" || ext == "img" || ext == "sub" || ext == "wav" || ext == "ape" || ext == "flac" || ext == "iso"
    }
}
