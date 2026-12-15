package io.homeassistant.companion.android.calls

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Qualifier
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

/** Dispatcher for blocking Telecom registration and ringtone lookup. */
@Qualifier
@Retention(AnnotationRetention.RUNTIME)
internal annotation class NativeCallIoDispatcher

@Module
@InstallIn(SingletonComponent::class)
internal object NativeCallModule {
    // This provider selects the dispatcher injected into the service.
    @Suppress("InjectDispatcher")
    @Provides
    @NativeCallIoDispatcher
    fun ioDispatcher(): CoroutineDispatcher = Dispatchers.IO
}
