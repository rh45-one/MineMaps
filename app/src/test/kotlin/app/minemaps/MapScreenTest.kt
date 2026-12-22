package app.minemaps

import android.location.Location
import androidx.car.app.HandshakeInfo
import androidx.car.app.model.Action
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.MessageTemplate
import androidx.car.app.navigation.model.MapWithContentTemplate
import androidx.car.app.testing.ScreenController
import androidx.car.app.testing.TestCarContext
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ApplicationProvider
import app.minemaps.car.CarMapActions
import app.minemaps.car.CarHostCapabilities
import app.minemaps.car.GoogleMapsOfferScreen
import app.minemaps.car.InvalidateScheduler
import app.minemaps.car.MapScreen
import app.minemaps.data.AppLanguage
import app.minemaps.data.SavedPlace
import app.minemaps.engine.data.NetState
import app.minemaps.location.LocationState
import app.minemaps.location.LocationStatus
import app.minemaps.nav.GoogleMapsMirror
import app.minemaps.nav.MirroredNavInfo
import app.minemaps.engine.routing.TurnDirection
import app.minemaps.ui.AppStrings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MapScreenTest {
    private class FakeActions : CarMapActions {
        override val following = MutableStateFlow(true)
        override val networkState = MutableStateFlow(NetState.OK)
        override val streetNames = MutableStateFlow(true)
        override val traffic = MutableStateFlow(true)
        override val roadAlertsEnabled = MutableStateFlow(true)
        var toggled = 0
        var zoomedIn = 0
        var zoomedOut = 0
        var trafficToggled = 0
        var alertsToggled = 0
        var shown: Pair<Double, Double>? = null
        var recentered = 0
        var flewTo: Pair<Double, Double>? = null

        override fun zoomIn() { zoomedIn++ }

        override fun zoomOut() { zoomedOut++ }

        override fun recenter() {
            recentered++
        }

        override fun flyTo(lat: Double, lon: Double) {
            flewTo = lat to lon
        }

        override fun toggleStreetNames() {
            toggled++
            streetNames.value = !streetNames.value
        }

        override fun toggleTraffic() {
            trafficToggled++
            traffic.value = !traffic.value
        }

        override fun toggleRoadAlerts() {
            alertsToggled++
            roadAlertsEnabled.value = !roadAlertsEnabled.value
        }

        override fun showPlace(lat: Double, lon: Double, title: String) {
            shown = lat to lon
        }
    }

    private fun place(i: Int) = SavedPlace("id$i", "Place $i", 48.85 + i * 0.01, 2.29, i.toLong())

    private fun fix(): Location = Location("test").apply {
        latitude = 48.8584
        longitude = 2.2945
    }

    private class Fixture(
        val actions: FakeActions,
        val places: MutableStateFlow<List<SavedPlace>>,
        val location: MutableStateFlow<LocationState>,
        val screen: MapScreen,
    )

    private fun fixture(
        permission: Boolean = true,
        places: List<SavedPlace> = emptyList(),
        status: LocationState = LocationState(fix(), LocationStatus.OK),
        limit: Int = 6,
        scheduler: InvalidateScheduler = InvalidateScheduler { _, _ -> },
        apiLevel: Int? = 7,
    ): Fixture {
        val ctx = TestCarContext.createCarContext(ApplicationProvider.getApplicationContext())
        apiLevel?.let { ctx.updateHandshakeInfo(HandshakeInfo("test", it)) }
        val actions = FakeActions()
        val placesFlow = MutableStateFlow(places)
        val locFlow = MutableStateFlow(status)
        val screen = MapScreen(ctx, actions, placesFlow, locFlow, { permission }, {}, { limit }, scheduler)
        ScreenController(screen).moveToState(Lifecycle.State.STARTED)
        return Fixture(actions, placesFlow, locFlow, screen)
    }

    private fun content(f: Fixture) = (f.screen.onGetTemplate() as MapWithContentTemplate).contentTemplate

    @Test
    fun returnsMapWithContentTemplateAndFourActionsIncludingPan() {
        val f = fixture()
        val t = f.screen.onGetTemplate()
        assertIs<MapWithContentTemplate>(t)
        val actions = t.mapController!!.mapActionStrip!!.actions
        assertEquals(4, actions.size)
        assertTrue(actions.contains(Action.PAN))
        assertIs<ListTemplate>(t.contentTemplate)
    }

    @Test
    fun deniedPermissionShowsMessageTemplate() {
        val f = fixture(permission = false)
        val c = content(f)
        assertIs<MessageTemplate>(c)
        assertEquals("Location permission is needed to show your position", c.message.toString())
        assertEquals("Grant on phone", c.actions[0].title.toString())
    }

    @Test
    fun listIsCappedAtContentLimit() {
        val f = fixture(places = (1..20).map { place(it) }, limit = 6)
        val c = content(f)
        assertIs<ListTemplate>(c)
        assertEquals(6, c.singleList!!.items.size)
    }

    @Test
    fun statusRowCountsTowardTheLimitAndOfflineShowsFirst() {
        val f = fixture(places = (1..20).map { place(it) }, limit = 6)
        f.actions.networkState.value = NetState.OFFLINE
        val c = content(f)
        assertIs<ListTemplate>(c)
        val items = c.singleList!!.items
        assertEquals(6, items.size)
        assertEquals("Offline \u2013 showing cached map", (items[0] as androidx.car.app.model.Row).title.toString())
    }

    @Test
    fun placesAreSortedByDistanceAndEmptyListHasMessage() {
        val f = fixture(places = listOf(place(30), place(1), place(10)))
        val items = (content(f) as ListTemplate).singleList!!.items
        assertEquals(listOf("Place 1", "Place 10", "Place 30"), items.map { (it as androidx.car.app.model.Row).title.toString() })
        val empty = fixture()
        val list = (content(empty) as ListTemplate).singleList!!
        assertEquals(0, list.items.size)
        assertEquals("Save places on your phone to see them here", list.noItemsMessage.toString())
    }

    @Test
    fun searchingStatusRowAppearsWithoutFix() {
        val f = fixture(places = listOf(place(1)), status = LocationState(null, LocationStatus.SEARCHING))
        val items = (content(f) as ListTemplate).singleList!!.items
        assertEquals("Finding your location\u2026", (items[0] as androidx.car.app.model.Row).title.toString())
    }

    @Test
    fun burstOfStateChangesYieldsAtMostTwoInvalidations() {
        val pending = ArrayList<() -> Unit>()
        var scheduled = 0
        val f = fixture(scheduler = InvalidateScheduler { _, action -> scheduled++; pending.add(action) })
        val afterStart = scheduled
        for (i in 1..10) f.places.value = (1..i).map { place(it) }
        assertTrue(scheduled - afterStart <= 1, "scheduled ${scheduled - afterStart} invalidations for 10 changes")
        pending.toList().also { pending.clear() }.forEach { it() }
        for (i in 11..20) f.places.value = (1..i).map { place(it) }
        assertTrue(scheduled - afterStart <= 2)
    }

    @Test
    fun rootScreenIsANavigationTemplateWithoutRouteInformation() {
        val ctx = TestCarContext.createCarContext(ApplicationProvider.getApplicationContext())
        ctx.updateHandshakeInfo(HandshakeInfo("test", 7))
        val actions = FakeActions()
        var places = 0
        val screen = app.minemaps.car.NavScreen(ctx, actions, MutableStateFlow(LocationState(fix(), LocationStatus.OK)), { true }, {}, { places++ }, InvalidateScheduler { _, _ -> })
        ScreenController(screen).moveToState(Lifecycle.State.STARTED)
        val t = screen.onGetTemplate()
        assertIs<androidx.car.app.navigation.model.NavigationTemplate>(t)
        assertEquals(null, t.navigationInfo)
        assertEquals(null, t.destinationTravelEstimate)
        val map = t.mapActionStrip!!.actions
        assertEquals(4, map.size)
        assertTrue(map.contains(Action.PAN))
        val strip = t.actionStrip!!.actions
        assertEquals(4, strip.size)
        val done = object : androidx.car.app.OnDoneCallback {
            override fun onSuccess(response: androidx.car.app.serialization.Bundleable?) {}

            override fun onFailure(response: androidx.car.app.serialization.Bundleable) {}
        }
        strip[0].onClickDelegate!!.sendClick(done)
        strip[1].onClickDelegate!!.sendClick(done)
        strip[2].onClickDelegate!!.sendClick(done)
        strip[3].onClickDelegate!!.sendClick(done)
        assertEquals(1, places)
        assertEquals(1, actions.toggled)
        assertEquals(1, actions.trafficToggled)
        assertEquals(1, actions.alertsToggled)
    }

    @Test
    fun googleMapsOfferProvidesTwoDrivingActionsAndSharesTheDecision() {
        val ctx = TestCarContext.createCarContext(ApplicationProvider.getApplicationContext())
        ctx.updateHandshakeInfo(HandshakeInfo("test", 1))
        val strings = AppStrings.forLanguage(AppLanguage.ENGLISH)
        val done = object : androidx.car.app.OnDoneCallback {
            override fun onSuccess(response: androidx.car.app.serialization.Bundleable?) {}
            override fun onFailure(response: androidx.car.app.serialization.Bundleable) { error("Click failed") }
        }
        val info = MirroredNavInfo("Turn right", "250 m", "5 min", TurnDirection.RIGHT)
        try {
            GoogleMapsMirror.onNotificationCleared()
            for ((button, follow) in listOf(strings.yes to true, strings.no to false)) {
                GoogleMapsMirror.onNotificationUpdated(info, null)
                val id = requireNotNull(GoogleMapsMirror.trip.value).id
                val screen = GoogleMapsOfferScreen(ctx, strings) { GoogleMapsMirror.answerOffer(id, it) }
                val template = screen.onGetTemplate()
                assertEquals(strings.continueGoogleMapsTitle, template.message.toString())
                assertEquals(listOf(strings.yes, strings.no), template.actions.map { it.title.toString() })
                template.actions.single { it.title.toString() == button }.onClickDelegate!!.sendClick(done)
                assertEquals(follow, GoogleMapsMirror.trip.value?.following)
                GoogleMapsMirror.onNotificationCleared()
            }
        } finally {
            GoogleMapsMirror.onNotificationCleared()
        }
    }

    @Test
    fun rootScreenWithoutPermissionOffersGrantAndShowsAMessage() {
        val ctx = TestCarContext.createCarContext(ApplicationProvider.getApplicationContext())
        val screen = app.minemaps.car.NavScreen(ctx, FakeActions(), MutableStateFlow(LocationState(null, LocationStatus.SEARCHING)), { false }, {}, {}, InvalidateScheduler { _, _ -> })
        ScreenController(screen).moveToState(Lifecycle.State.STARTED)
        val t = screen.onGetTemplate() as androidx.car.app.navigation.model.NavigationTemplate
        assertEquals("Grant on phone", t.actionStrip!!.actions[1].title.toString())
        assertIs<androidx.car.app.navigation.model.MessageInfo>(t.navigationInfo)
    }

    @Test
    fun rootUsesMapControlsOnlyWhenSupportedByNegotiatedHost() {
        for (level in listOf(null, 1, 2, 6, 7)) {
            for (permission in listOf(false, true)) {
                val ctx = TestCarContext.createCarContext(ApplicationProvider.getApplicationContext())
                level?.let { ctx.updateHandshakeInfo(HandshakeInfo("test", it)) }
                val screen = app.minemaps.car.NavScreen(ctx, FakeActions(), MutableStateFlow(LocationState(fix(), LocationStatus.OK)), { permission }, {}, {}, InvalidateScheduler { _, _ -> })
                val template = screen.onGetTemplate() as androidx.car.app.navigation.model.NavigationTemplate
                if ((level ?: 1) >= 2) {
                    assertEquals(4, template.mapActionStrip!!.actions.size)
                } else {
                    assertEquals(null, template.mapActionStrip)
                    assertEquals(if (permission) 4 else 2, template.actionStrip!!.actions.size)
                }
            }
        }
    }

    @Test
    fun apiOneZoomAndRecenterControlsRemainUsable() {
        val ctx = TestCarContext.createCarContext(ApplicationProvider.getApplicationContext())
        ctx.updateHandshakeInfo(HandshakeInfo("test", 1))
        val actions = FakeActions()
        val screen = app.minemaps.car.NavScreen(ctx, actions, MutableStateFlow(LocationState(fix(), LocationStatus.OK)), { true }, {}, {}, InvalidateScheduler { _, _ -> })
        val template = screen.onGetTemplate() as androidx.car.app.navigation.model.NavigationTemplate
        val done = object : androidx.car.app.OnDoneCallback {
            override fun onSuccess(response: androidx.car.app.serialization.Bundleable?) {}
            override fun onFailure(response: androidx.car.app.serialization.Bundleable) { error("Click failed") }
        }
        template.actionStrip!!.actions.drop(1).forEach { it.onClickDelegate!!.sendClick(done) }
        assertEquals(1, actions.zoomedIn)
        assertEquals(1, actions.zoomedOut)
        assertEquals(1, actions.recentered)
    }

    @Test
    fun placesUsePlainContentBeforeApiSevenIncludingUnknownHandshake() {
        for (level in listOf(null, 1, 2, 6, 7)) {
            for (permission in listOf(false, true)) {
                val template = fixture(permission = permission, apiLevel = level).screen.onGetTemplate()
                val content = if ((level ?: 1) >= 7) {
                    assertIs<MapWithContentTemplate>(template).contentTemplate
                } else {
                    template
                }
                if (permission) assertIs<ListTemplate>(content) else assertIs<MessageTemplate>(content)
            }
        }
    }

    @Test
    fun searchResultsRespectHostApiAndListLimit() {
        val results = (1..20).map {
            app.minemaps.search.SearchResult("Result $it", "", "", 48.85, 2.29, null, null, null)
        }
        for (level in listOf(null, 1, 2, 6, 7)) {
            val ctx = TestCarContext.createCarContext(ApplicationProvider.getApplicationContext())
            level?.let { ctx.updateHandshakeInfo(HandshakeInfo("test", it)) }
            assertEquals(level ?: 1, CarHostCapabilities.apiLevel(ctx))
            val limit = CarHostCapabilities.listLimit(ctx)
            assertTrue(limit > 0)
            if ((level ?: 1) < 2) assertEquals(6, limit)
            val template = app.minemaps.car.SearchResultsScreen(ctx, results, FakeActions()).onGetTemplate()
            val content = if ((level ?: 1) >= 7) {
                assertIs<MapWithContentTemplate>(template).contentTemplate
            } else {
                template
            }
            assertEquals(minOf(limit, results.size), assertIs<ListTemplate>(content).singleList!!.items.size)
        }
    }
}
