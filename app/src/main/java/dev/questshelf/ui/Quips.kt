package dev.questshelf.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextOverflow
import kotlinx.coroutines.delay
import kotlin.random.Random

/**
 * The situations that may get a playful second line, each with its lines. A playful line is
 * always shown under a plain status line, never instead of it, and only for waits, empty pages and
 * good news. There is deliberately no situation for anything about archive, kept data or saves,
 * deleting (a download, old game data, the downloaded files), refused updates, failures, retries,
 * permissions, the archive helper, or a system prompt the user has to answer: those are plain only
 * (see [mustStayPlain], [noticeQuip]). A line never claims what the plain line above it may
 * contradict (a place in line, a kind of server, a step).
 */
enum class QuipSituation(val lines: List<String>) {
    LoadingLibrary(
        listOf(
            "Dusting off the shelves.",
            "Fetching the list. The list is fetching back.",
            "Asking the catalog nicely.",
            "Alphabetising imaginary worlds.",
            "Unrolling the game scroll.",
            "Packets in transit. Very important packets.",
            "Stocking the shelf, one title at a time.",
            "Polishing the cover art.",
            "Almost there. Shelves are heavy.",
        ),
    ),
    ScanningInstalled(
        listOf(
            "Taking a quick inventory.",
            "Counting games. Carry the one.",
            "Peeking at the shelf you already have.",
            "Making a list, checking it once.",
            "Who's installed? Roll call!",
            "Matching game boxes to games.",
            "Reading the labels on every jar.",
            "Tallying up your virtual worlds.",
        ),
    ),
    MeasuringStorage(
        listOf(
            "Getting out the very large ruler.",
            "Weighing gigabytes. They're heavier than they look.",
            "Counting every byte twice for luck.",
            "Checking how much room is in the closet.",
            "Measuring the digital cupboard.",
            "Finding out where the space went.",
            "Bytes, sorted by size and attitude.",
            "Doing storage maths. No calculators harmed.",
        ),
    ),
    CheckingUpdates(
        listOf(
            "Seeing what's new since last time.",
            "Comparing version numbers. Thrilling stuff.",
            "Asking every game if it's feeling new.",
            "Checking the catalog for fresh builds.",
            "Looking for shiny new numbers.",
            "Hunting for patch notes in the wild.",
            "Is it update o'clock? Let's find out.",
            "Lining up old and new, side by side.",
        ),
    ),
    WaitingForDownload(
        listOf(
            "Forming an orderly queue.",
            "One download at a time keeps Wi-Fi sane.",
            "Your turn is coming. Patience, pixels.",
            "Holding your place in line.",
            "Queueing like a polite download.",
            "Waiting in the lobby.",
            "Good things come to those in queues.",
        ),
    ),
    GettingReady(
        listOf(
            "Stretching before the big download.",
            "Lacing up the download boots.",
            "Warming up the Wi-Fi.",
            "Measuring twice, downloading once.",
            "Rolling out the welcome mat.",
            "Prepping the landing zone.",
        ),
    ),
    CheckingGameData(
        listOf(
            "Making sure we don't download what you already have.",
            "Reading big files so your Wi-Fi doesn't have to.",
            "Checksumming. It's like proofreading, for bytes.",
            "Comparing fingerprints, byte by byte.",
            "Skipping the download if this checks out.",
            "Every byte gets a quick once-over.",
            "Sparing you a download, hopefully.",
            "Big file, careful eyes.",
        ),
    ),
    Downloading(
        listOf(
            "Counting bytes so you don't have to.",
            "Bytes inbound. Please keep arms inside the headset.",
            "Good time to drink some water.",
            "Stretch your neck. The download won't mind.",
            "Your Wi-Fi is doing reps.",
            "Filling the shelf, one megabyte at a time.",
            "Downloading at the speed of your router.",
            "Assembling worlds from tiny pieces.",
            "The progress bar is making progress.",
            "Pixels are boarding the train.",
            "A perfect moment to clean your lenses.",
            "Bytes are arriving in roughly the right order.",
        ),
    ),
    SlowDownload(
        listOf(
            "Your Wi-Fi is taking the scenic route.",
            "Slow and steady. Mostly slow.",
            "Moving closer to the router helps. Really.",
            "The bytes stopped to admire the view.",
            "This one's a marathon, not a sprint.",
            "Still going. We believe in it.",
            "The internet is thinking about it.",
            "Slow lane, but still in the race.",
        ),
    ),
    Verifying(
        listOf(
            "Making sure every byte arrived in one piece.",
            "Counting the bytes we were promised.",
            "Proofreading gigabytes.",
            "Checking the parcel before signing for it.",
            "Every byte present and accounted for?",
            "Running the fingerprint check.",
            "Quality control, VR edition.",
            "Almost done. Just double-checking.",
        ),
    ),
    CheckingApp(
        listOf(
            "Reading the label on the box.",
            "Making sure this is the game you asked for.",
            "Checking names and version numbers.",
            "Quick look before it goes to Android.",
            "Inspecting the package. Politely.",
            "Peeking at the app's ID card.",
            "One last look before installing.",
            "Comparing notes with what's installed.",
        ),
    ),
    HandingOver(
        listOf(
            "Passing the game to Android, carefully.",
            "Packing it up for the installer.",
            "Carrying the game to the front door.",
            "Handing over. Firm handshake.",
            "Loading the delivery truck.",
            "Sliding it across the counter.",
        ),
    ),
    WaitingForInstall(
        listOf(
            "One install at a time. Android insists.",
            "Patiently waiting its turn.",
            "Ready and waiting in the wings.",
            "Queued for its moment on stage.",
            "Taking turns, like civilised software.",
            "Holding the door for the next one.",
        ),
    ),
    PlacingData(
        listOf(
            "Carrying the big boxes upstairs.",
            "Moving furniture into the new place.",
            "Heavy lifting in progress.",
            "Putting game data where the game expects it.",
            "Unpacking the extra-large suitcases.",
            "Arranging the levels on the shelf.",
            "Shuffling gigabytes into their seats.",
            "This is the heavy part. Hang on.",
        ),
    ),
    /** Only while Android's list is checked for the new version: the step that deletes files is plain. */
    Finishing(
        listOf(
            "Waiting for Android to update its list.",
            "Final touches.",
            "Making it official.",
            "Waiting for the paperwork to clear.",
            "Nearly there. Promise.",
        ),
    ),
    DownloadsEmpty(
        listOf(
            "The download lane is wide open.",
            "Quiet in here. Suspiciously quiet.",
            "Your Wi-Fi is on a break.",
        ),
    ),
    UpToDate(
        listOf(
            "Your shelf is fresh out of the oven.",
            "Nothing new. Go play something.",
            "All caught up. Rare and beautiful.",
        ),
    ),
    SearchEmpty(
        listOf(
            "Even the search is surprised.",
            "Try fewer letters, or different ones.",
        ),
    ),
    FilterEmpty(listOf("A blank shelf, full of potential.")),
    StorageTidy(
        listOf(
            "No crumbs left behind.",
            "Spotless. The headset thanks you.",
        ),
    ),
    Installed(
        listOf(
            "Have fun in there.",
            "Mind the furniture.",
            "Clear your play area and enjoy.",
        ),
    ),
    Updated(
        listOf(
            "Fresh build, freshly shelved.",
            "New version, who dis.",
            "Patched and ready.",
        ),
    ),
}

/**
 * Line [slot] of [situation]'s rotation: the lines go round in shuffled bags, each bag holding every
 * line once, and a new bag never starts with the line the previous one ended on, so no line repeats
 * until all were shown and never twice in a row. The same [seed] and [slot] always give the same line.
 */
fun quipLine(situation: QuipSituation, seed: Long, slot: Long): String {
    val lines = situation.lines
    if (lines.size == 1) return lines.single()
    // Two lines simply take turns.
    if (lines.size == 2) return lines[((slot + (seed and 1L)) % 2).toInt()]
    val round = slot / lines.size
    val bag = bagOf(lines, seed, situation, round)
    val index = (slot % lines.size).toInt()
    if (round > 0 && index <= 1) {
        // Keep the seam between two bags free of a repeat.
        val previousLast = bagOf(lines, seed, situation, round - 1).last()
        if (bag.first() == previousLast) return if (index == 0) bag[1] else bag[0]
    }
    return bag[index]
}

private fun bagOf(lines: List<String>, seed: Long, situation: QuipSituation, round: Long): List<String> =
    lines.shuffled(Random(seed * 31 + situation.ordinal * 1_000_003L + round))

/**
 * How playful lines behave. In the app: shown after a wait of [delayMs], changed every [rotateMs],
 * from a seed picked when the app starts. Screenshot tests use no delay, no rotation and a fixed seed.
 */
data class QuipConfig(val delayMs: Long = 2_000, val rotateMs: Long = 8_000, val seed: Long = Random.nextLong())

val LocalQuips = staticCompositionLocalOf { QuipConfig() }

/** The "Playful messages" setting, provided by `AppRoot`. Off where nothing provides it. */
val LocalPlayful = compositionLocalOf { false }

/**
 * The rotation slot [now] falls in. Taken from the wall clock, so a page opened again carries on
 * where the rotation is instead of starting over at the same first line. 0 when lines do not rotate.
 */
fun quipSlot(now: Long, rotateMs: Long): Long = if (rotateMs <= 0) 0 else Math.floorDiv(now, rotateMs)

/**
 * Which situation's line to show: the one [wanted] now, except that a switch between a download's
 * normal and slow lines waits for the next rotation slot (the speed crosses the threshold often, and
 * the line would change with it). [shown] is the situation shown in [shownSlot]; [slot] is the slot now.
 * A wait that ends (null) ends the line at once.
 */
fun quipSituationToShow(shown: QuipSituation?, shownSlot: Long, wanted: QuipSituation?, slot: Long): QuipSituation? {
    val speedOnly = setOf(shown, wanted) == setOf(QuipSituation.Downloading, QuipSituation.SlowDownload)
    return if (speedOnly && slot == shownSlot) shown else wanted
}

/** The situation a playful line was last shown for, and in which slot. */
private class ShownQuip {
    var situation: QuipSituation? = null
    var slot: Long = 0
}

/**
 * The playful line to show under a plain status for [situation] right now, or null: when there is
 * no situation, playful messages are turned off in Settings, or the wait is younger than the delay.
 * The delay runs once when a wait begins; a change from one situation to another does not hide the
 * line again. [key] tells waits apart (a task id), so two rows do not show the same line.
 */
@Composable
fun rememberQuip(situation: QuipSituation?, key: Any? = null): String? {
    val enabled = LocalPlayful.current
    val config = LocalQuips.current
    val clock = LocalClock.current
    val wanted = situation.takeIf { enabled }
    val waiting = wanted != null
    val delayed by produceState(initialValue = config.delayMs <= 0, waiting, key, config.delayMs) {
        if (!waiting) {
            value = false
            return@produceState
        }
        if (config.delayMs > 0) {
            value = false
            delay(config.delayMs)
        }
        value = true
    }
    val slot by produceState(quipSlot(clock(), config.rotateMs), clock, config.rotateMs) {
        if (config.rotateMs <= 0) return@produceState
        while (true) {
            delay(config.rotateMs - Math.floorMod(clock(), config.rotateMs))
            value = quipSlot(clock(), config.rotateMs)
        }
    }
    val last = remember(key) { ShownQuip() }
    val shown = quipSituationToShow(last.situation, last.slot, wanted, slot)
    SideEffect {
        last.situation = shown
        last.slot = slot
    }
    if (shown == null || !delayed) return null
    return quipLine(shown, config.seed + (key?.hashCode() ?: 0), slot)
}

/** A playful line, quieter than the plain line above it. */
@Composable
fun QuipText(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        modifier = modifier.testTag(QUIP_TAG),
        style = MaterialTheme.typography.bodySmall,
        fontStyle = FontStyle.Italic,
        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

/** [rememberQuip] and [QuipText] together: nothing when there is no line to show. */
@Composable
fun Quip(situation: QuipSituation?, modifier: Modifier = Modifier, key: Any? = null) {
    rememberQuip(situation, key)?.let { QuipText(it, modifier) }
}

/** Test tag of every playful line, so tests can prove where they never appear. */
const val QUIP_TAG = "quip"
