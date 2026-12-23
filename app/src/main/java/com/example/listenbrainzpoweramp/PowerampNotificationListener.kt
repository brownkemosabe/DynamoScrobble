package com.example.listenbrainzpoweramp

import io.github.brownkemosabe.dynamoscrobble.PlaybackNotificationListener

/**
 * The only class left at the app's original address, and it must stay here with this name.
 *
 * Android ties Notification access to this exact class name. Moving it would silently switch detection off for everyone who
 * already granted access. All behaviour lives in [PlaybackNotificationListener].
 */
class PowerampNotificationListener : PlaybackNotificationListener()
