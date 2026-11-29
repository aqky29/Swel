package com.music.bitchord.data.discord

/**
 * Swel's own Discord application, shared by the phone and desktop presence.
 *
 * Discord reads more off this id than the code suggests. The local socket on
 * the desktop titles the activity with the application's registered name, some
 * Discord surfaces do the same for a gateway activity that carries it, and an
 * activity with no `large_image` shows the application's icon. Both come from
 * the developer portal entry, so the name there has to stay "Swel".
 *
 * It replaced BitChord's id, inherited from upstream, whose name and icon
 * showed on every presence.
 */
object DiscordApplication {
    const val ID = "1575764776468881549"

    /**
     * Swel's registered Discord application icon, sent as `small_image` on
     * track presences (and as `large_image` when a track has no artwork).
     */
    const val ICON_URL =
        "https://cdn.discordapp.com/app-icons/$ID/821b3e5f06d0ae8ab74266872e34fe27.png?size=256"
}
