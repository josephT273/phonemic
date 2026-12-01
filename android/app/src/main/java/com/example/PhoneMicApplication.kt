package com.example

import android.app.Application
import com.t273.mic.di.PhoneMicContainer

class PhoneMicApplication : Application() {
  lateinit var container: PhoneMicContainer
    private set

  override fun onCreate() {
    super.onCreate()
    container = PhoneMicContainer(this)
  }
}
