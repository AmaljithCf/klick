package app.klick.p2p

import android.content.Context
import app.klick.crypto.KeystoreManager
import app.klick.data.local.ConnectRepository
import app.klick.data.local.GroupRepository
import app.klick.data.local.PeerRepository
import app.klick.data.local.TextMessageStore
import app.klick.data.local.VoiceDropDatabase
import app.klick.data.local.VoiceDropStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** Application-scoped single-source-of-truth runtime for Klick. */
object P2pRuntime {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile private var keystoreRef: KeystoreManager? = null
    @Volatile private var dbRef: VoiceDropDatabase? = null
    @Volatile private var peerRepoRef: PeerRepository? = null
    @Volatile private var groupRepoRef: GroupRepository? = null
    @Volatile private var connectRepoRef: ConnectRepository? = null
    @Volatile private var dropStoreRef: VoiceDropStore? = null
    @Volatile private var textStoreRef: TextMessageStore? = null
    @Volatile private var transportRef: IrohP2pTransport? = null
    @Volatile private var monitorRef: NetworkMonitor? = null

    fun keystore(context: Context): KeystoreManager =
        keystoreRef ?: synchronized(this) {
            keystoreRef ?: KeystoreManager(context.applicationContext).also { keystoreRef = it }
        }

    fun database(context: Context): VoiceDropDatabase =
        dbRef ?: synchronized(this) {
            val app = context.applicationContext
            dbRef ?: VoiceDropDatabase.getInstance(app, keystore(app)).also { dbRef = it }
        }

    fun peers(context: Context): PeerRepository =
        peerRepoRef ?: synchronized(this) {
            val app = context.applicationContext
            peerRepoRef ?: PeerRepository(keystore(app), app).also { repo ->
                repo.attachDatabaseMirror(database(app))
                peerRepoRef = repo
            }
        }

    fun groups(context: Context): GroupRepository =
        groupRepoRef ?: synchronized(this) {
            val app = context.applicationContext
            peers(app) // ensure friends mirror is populated before FK checks
            groupRepoRef ?: GroupRepository(database(app)).also { groupRepoRef = it }
        }

    fun connects(context: Context): ConnectRepository =
        connectRepoRef ?: synchronized(this) {
            val app = context.applicationContext
            connectRepoRef ?: ConnectRepository(database(app)).also { connectRepoRef = it }
        }

    fun voiceDrops(context: Context): VoiceDropStore =
        dropStoreRef ?: synchronized(this) {
            val app = context.applicationContext
            dropStoreRef ?: VoiceDropStore(app, keystore(app), database(app)).also { dropStoreRef = it }
        }

    fun textMessages(context: Context): TextMessageStore =
        textStoreRef ?: synchronized(this) {
            val app = context.applicationContext
            textStoreRef ?: TextMessageStore(keystore(app), database(app)).also { textStoreRef = it }
        }

    fun transport(context: Context): IrohP2pTransport =
        transportRef ?: synchronized(this) {
            val app = context.applicationContext
            val devRelay = app.getSharedPreferences("profile", 0).getString("dev_relay_override", "") ?: ""
            transportRef ?: IrohP2pTransport(app, keystore(app), peers(app), devRelay).also { transportRef = it }
        }

    fun start(context: Context) {
        val app = context.applicationContext
        peers(app)
        groups(app)
        val t = transport(app)
        val mon = monitorRef ?: synchronized(this) {
            monitorRef ?: NetworkMonitor(app, t).also { monitorRef = it }
        }
        mon.start()
        scope.launch { t.start() }
    }
}
