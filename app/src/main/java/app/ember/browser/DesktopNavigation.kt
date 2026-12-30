package app.ember.browser

/** A link inherits the source viewport without saving a preference for the destination. */
internal object DesktopNavigation {
    fun useDesktop(siteEnabled: Boolean, sourceDesktop: Boolean, followingLink: Boolean): Boolean =
        siteEnabled || (followingLink && sourceDesktop)
}
