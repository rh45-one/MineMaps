package app.minemaps.car

import androidx.activity.OnBackPressedCallback
import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.model.Action
import androidx.car.app.model.MessageTemplate
import app.minemaps.ui.AppStrings

internal class GoogleMapsOfferScreen(
    carContext: CarContext,
    private val strings: AppStrings,
    private val answer: (Boolean) -> Unit,
) : Screen(carContext) {
    init {
        carContext.onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = answer(false)
        })
    }

    override fun onGetTemplate(): MessageTemplate = MessageTemplate.Builder(strings.continueGoogleMapsTitle)
        .addAction(Action.Builder().setTitle(strings.yes).setOnClickListener { answer(true) }.build())
        .addAction(Action.Builder().setTitle(strings.no).setOnClickListener { answer(false) }.build())
        .build()
}
