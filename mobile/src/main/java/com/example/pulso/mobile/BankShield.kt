package com.example.pulso.mobile

/** Apps de banco: al verlas delante, Pulso se apaga y se oculta (ver [ServiceSwitch]). */
object BankShield {

    private val BANK_PACKAGES = setOf(
        "com.yellowpepper.pichincha",
        "com.produbanco",
        "com.bancodeguayaquil",
        "com.blu.de.diners.club",
        "com.appdeuna.wallet",
        "com.paypal.android.p2pmobile",
    )

    fun isBank(pkg: String) = pkg in BANK_PACKAGES
}
