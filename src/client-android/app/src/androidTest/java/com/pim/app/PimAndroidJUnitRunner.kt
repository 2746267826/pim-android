package com.pim.app

import android.app.Activity
import android.content.Intent
import androidx.test.runner.AndroidJUnitRunner

/** Keeps existing activity tests focused on their feature while Q01 tests exercise the real gate. */
class PimAndroidJUnitRunner : AndroidJUnitRunner() {
    override fun newActivity(cl: ClassLoader, className: String, intent: Intent): Activity {
        if (className == MainActivity::class.java.name &&
            !intent.getBooleanExtra(EXTRA_REQUIRE_ACCOUNT_GATE, false)
        ) {
            intent.putExtra(MainActivity.EXTRA_SKIP_ACCOUNT_GATE_FOR_TESTS, true)
        }
        return super.newActivity(cl, className, intent)
    }

    companion object {
        const val EXTRA_REQUIRE_ACCOUNT_GATE = "com.pim.app.test.REQUIRE_ACCOUNT_GATE"
    }
}
