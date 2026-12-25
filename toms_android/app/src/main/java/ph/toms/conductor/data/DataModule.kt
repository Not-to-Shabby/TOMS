package ph.toms.conductor.data

import android.content.Context
import androidx.room.Room
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.util.concurrent.TimeUnit
import javax.inject.Singleton
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory
import okhttp3.OkHttpClient
import okhttp3.logging.HttpLoggingInterceptor
import ph.toms.conductor.data.db.ALL_MIGRATIONS
import ph.toms.conductor.data.db.DatabaseKeyProvider
import ph.toms.conductor.data.db.TomsDatabase
import ph.toms.conductor.feedback.DeviceFeedback
import ph.toms.conductor.feedback.Feedback
import ph.toms.conductor.security.KeystoreSecretCipher
import ph.toms.conductor.security.SecretCipher
import ph.toms.conductor.settings.DeviceConfigStore
import ph.toms.conductor.settings.PrefsDeviceConfig
import ph.toms.conductor.settings.PrefsSettings
import ph.toms.conductor.settings.SettingsStore
import ph.toms.conductor.BuildConfig
import ph.toms.conductor.ble.AndroidBleReturnMachineLink
import ph.toms.conductor.ble.PrefsRmMachineTrust
import ph.toms.conductor.ble.RealRmProvisioner
import ph.toms.conductor.ble.RealRmReadIntake
import ph.toms.conductor.ble.ReturnMachineLink
import ph.toms.conductor.ble.RmKeyEnrolment
import ph.toms.conductor.ble.RmKeyService
import ph.toms.conductor.ble.RealRmKeyEnrolment
import ph.toms.conductor.ble.RmMachineTrust
import ph.toms.conductor.ble.RmProvisioner
import ph.toms.conductor.ble.RmReadIntake
import ph.toms.conductor.domain.TomsConfig
import ph.toms.conductor.service.AndroidShiftServiceController
import ph.toms.conductor.service.ShiftServiceController
import ph.toms.conductor.sync.AndroidUplinkManager
import ph.toms.conductor.sync.CardRegistrySync
import ph.toms.conductor.sync.ConfigSync
import ph.toms.conductor.sync.ConductorAuthService
import ph.toms.conductor.sync.EventUploader
import ph.toms.conductor.sync.OutboxFlusher
import ph.toms.conductor.sync.RetrofitEventUploader
import ph.toms.conductor.sync.UplinkManager
import ph.toms.conductor.sync.UploadKick
import ph.toms.conductor.sync.UploadStats
import ph.toms.conductor.sync.WorkManagerUploadKick
import ph.toms.conductor.telemetry.DeviceStatusReporter
import ph.toms.conductor.telemetry.RealDeviceStatusReporter

@Module
@InstallIn(SingletonComponent::class)
abstract class DataModule {
    @Binds
    abstract fun sessionRepository(impl: ServerSessionRepository): SessionRepository

    @Binds
    abstract fun conductorSessionStore(impl: PrefsSessionStore): ConductorSessionStore

    @Binds
    abstract fun conductorAuthService(impl: RetrofitEventUploader): ConductorAuthService

    @Binds
    abstract fun feedback(impl: DeviceFeedback): Feedback

    @Binds
    abstract fun settings(impl: PrefsSettings): SettingsStore

    @Binds
    abstract fun deviceConfig(impl: PrefsDeviceConfig): DeviceConfigStore

    @Binds
    abstract fun uploader(impl: RetrofitEventUploader): EventUploader

    @Binds
    abstract fun cardRegistrySync(impl: RetrofitEventUploader): CardRegistrySync

    @Binds
    abstract fun configSync(impl: RetrofitEventUploader): ConfigSync

    @Binds
    abstract fun returnMachineLink(impl: AndroidBleReturnMachineLink): ReturnMachineLink

    @Binds @Singleton
    abstract fun rmBindingStore(impl: ph.toms.conductor.ble.PrefsRmBindingStore): ph.toms.conductor.ble.RmBindingStore

    @Binds
    abstract fun rmMachineTrust(impl: PrefsRmMachineTrust): RmMachineTrust

    @Binds
    abstract fun rmReadIntake(impl: RealRmReadIntake): RmReadIntake

    @Binds
    abstract fun rmProvisioner(impl: RealRmProvisioner): RmProvisioner

    @Binds
    abstract fun rmKeyEnrolment(impl: RealRmKeyEnrolment): RmKeyEnrolment

    @Binds
    abstract fun rmKeyService(impl: RetrofitEventUploader): RmKeyService

    @Binds
    abstract fun pairService(impl: ph.toms.conductor.enrol.HttpPairService): ph.toms.conductor.enrol.PairService

    @Binds
    abstract fun uplinkManager(impl: AndroidUplinkManager): UplinkManager

    @Binds
    abstract fun shiftServiceController(impl: AndroidShiftServiceController): ShiftServiceController

    @Binds
    abstract fun uploadKick(impl: WorkManagerUploadKick): UploadKick
}

@Module
@InstallIn(SingletonComponent::class)
object ProvidersModule {

    @Provides @Singleton
    fun database(@ApplicationContext context: Context): TomsDatabase {
        System.loadLibrary("sqlcipher")
        context.deleteDatabase("toms.db")
        val factory = SupportOpenHelperFactory(DatabaseKeyProvider(context).passphrase())
        return Room.databaseBuilder(context, TomsDatabase::class.java, "toms_enc.db")
            .openHelperFactory(factory)
            .addMigrations(*ALL_MIGRATIONS)
            .build()
    }

    @Provides @Singleton
    fun secretCipher(): SecretCipher = KeystoreSecretCipher()

    /** What the phone works from before any fares are downloaded: nothing, unless a debug build asks for the test fares. */
    @Provides @Singleton
    fun initialConfig(): InitialConfig = InitialConfig(if (BuildConfig.TEST_FARES) TestConfig.config else TomsConfig.EMPTY)

    @Provides @Singleton
    fun deviceId(config: DeviceConfigStore): String = config.deviceId

    /** Survey layouts: only a debug build can switch, and only then is anything logged. */
    @Provides @Singleton
    fun layoutTest(@dagger.hilt.android.qualifiers.ApplicationContext context: android.content.Context): ph.toms.conductor.ui.layout.LayoutTest =
        ph.toms.conductor.ui.layout.LayoutTest(
            available = BuildConfig.LAYOUT_TEST,
            appVersion = BuildConfig.VERSION_NAME,
            log = ph.toms.conductor.ui.layout.FileUsabilityLog(java.io.File(context.filesDir, "usability_log.csv")),
        )

    @Provides @Singleton
    fun okHttpClient(): OkHttpClient =
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .addInterceptor(HttpLoggingInterceptor().apply { level = HttpLoggingInterceptor.Level.BASIC })
            .build()

    @Provides @Singleton
    fun tripRepository(db: TomsDatabase, deviceId: String, uploadKick: UploadKick) =
        TripRepository(db, deviceId, uploadKick = uploadKick)

    @Provides @Singleton
    fun uploadStats() = UploadStats()

    @Provides @Singleton
    fun flusher(db: TomsDatabase, uploader: EventUploader, stats: UploadStats) =
        OutboxFlusher(db.outbox(), uploader, stats = stats)

    @Provides @Singleton
    fun deviceStatusReporter(
        tripRepository: TripRepository,
        db: TomsDatabase,
        uplink: UplinkManager,
        rmLink: ReturnMachineLink,
        stats: UploadStats,
        @ApplicationContext context: Context,
    ): DeviceStatusReporter = RealDeviceStatusReporter(
        trips = tripRepository, outbox = db.outbox(), events = db.events(),
        uplink = uplink, rmLink = rmLink, stats = stats, context = context,
    )
}
