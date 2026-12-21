package com.openlattice.chronicle.services.upload

import com.openlattice.chronicle.collection.AndroidInAppSection
import com.openlattice.chronicle.collection.AndroidNotificationEntry
import com.openlattice.chronicle.collection.AndroidSharedDeviceUseAnswer
import com.openlattice.chronicle.collection.AndroidSystemEvent
import com.openlattice.chronicle.i18n.Messages
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException

/*
 * The four Android types split out of App Usage on 19 Dec 2026. Each has its own table in the PG19 storage layout
 * (V4__records.sql) and nothing in the V17 layout, which every new server replaces: there, the upload is refused
 * instead of being stored somewhere a download would not find it.
 */

private fun modern(ingest: StorageIngest?, table: String): StorageIngest = ingest
    ?: throw ResponseStatusException(
        HttpStatus.NOT_IMPLEMENTED, Messages.format("error.server.storageLayoutRequired", table),
    )

/** System Events: usage-log types 15-18 and 26-29 and Chronicle's own system rows (`android_system_events`). */
public class AndroidSystemEventsUploadService {
    internal fun upload(ingest: StorageIngest?, data: List<AndroidSystemEvent>): Int =
        if (data.isEmpty()) 0 else modern(ingest, "android_system_events").androidSystemEvent(data)
}

/** In-App Sections: the activity class of App Usage rows of types 1, 2 and 23 (`android_in_app_sections`). */
public class AndroidInAppSectionsUploadService {
    internal fun upload(ingest: StorageIngest?, data: List<AndroidInAppSection>): Int =
        if (data.isEmpty()) 0 else modern(ingest, "android_in_app_sections").androidInAppSection(data)
}

/** Shared Device Use: answered prompts and the usage span each labels (`android_shared_device_use`). */
public class AndroidSharedDeviceUseUploadService {
    internal fun upload(ingest: StorageIngest?, data: List<AndroidSharedDeviceUseAnswer>): Int =
        if (data.isEmpty()) 0 else modern(ingest, "android_shared_device_use").androidSharedDeviceUse(data)
}

/** Notifications: usage-log types 10 and 12 (`android_notifications`). The model refuses other types. */
public class AndroidNotificationsUploadService {
    internal fun upload(ingest: StorageIngest?, data: List<AndroidNotificationEntry>): Int =
        if (data.isEmpty()) 0 else modern(ingest, "android_notifications").androidNotificationEntry(data)
}
