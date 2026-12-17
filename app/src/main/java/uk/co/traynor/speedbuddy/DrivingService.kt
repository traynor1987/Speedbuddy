package uk.co.traynor.speedbuddy

import android.Manifest
import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.*
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

// Process-local live state. The service owns location; activity recreation simply re-subscribes.
data class DriveState(
    val active: Boolean = false, val speedMph: Double? = null, val limitMph: Int? = null,
    val fix: Fix? = null, val road: RoadMatch? = null, val alert: Alert? = null,
    val decision: CameraDecision = CameraDecision(null, null, false, "Waiting for GPS"),
    val dataAgeMs: Long? = null, val status: String = "Start driving mode", val overspeed: Boolean = false,
    val mapStatus: String = "No map request yet",
    val upcoming: UpcomingLimit? = null, val publicCameraCount: Int = 0, val userCameraCount: Int = 0,
    val importedCameraCount: Int = 0, val importedNearbyCount: Int = 0,
    val roadDataStatus: String = "", val limitDecision: LimitDecision? = null,
    val limitPresentation: LimitDecision?=null,
    val sourceLimitMph: Int? = null, val tooEarlyAvailable: Boolean = false,
    val awaitingBoundary: Boolean = false, val coverageTiles: Int = 0, val targetTiles: Int = 0,
    val turns: List<TurnLimit> = emptyList(), val alertPositionFresh: Boolean = true,
    val averageSection: ActiveAverageSection? = null,
    val mockFix: Boolean = false,
    val roadDecisionElapsedMs: Long? = null,val pendingConfirmedLimit: Boolean = false,
    val pendingLimitAnchor: Fix?=null,val pendingLimitDistanceM: Double=0.0,
    val roadCacheRevision: Long = 0L,val boundaryAvailable: Boolean = false,val correctionMessage: String = "",
    val roadRequestKind: String = "No request",val subdivisionLevel: Int? = null,val currentRegionStatus: String = "Idle",val completedRoadRegions: Int = 0,
    /** Passive context only: a known zone is never treated as an active mobile camera report. */
    val mobileEnforcementZones: List<MobileEnforcementZone> = emptyList(),
    val roadData: RoadDataDiagnostics=RoadDataDiagnostics(),
)
object DriveBus {
    private val mutable = MutableStateFlow(DriveState())
    val state = mutable.asStateFlow()
    private val publicationListeners=mutableSetOf<(DriveState)->Unit>()
    @Synchronized internal fun addPublicationListener(listener: (DriveState)->Unit) { publicationListeners.add(listener) }
    @Synchronized internal fun removePublicationListener(listener: (DriveState)->Unit) { publicationListeners.remove(listener) }
    @Synchronized internal fun freezeDiagnostics() {
        DiagnosticsInspection.freeze(mutable.value,RoadDecisionFlight.recorder.snapshot(),SystemClock.elapsedRealtime(),System.currentTimeMillis())
    }
    @Synchronized fun set(state: DriveState) {
        if(state.fix!=null && mutable.value.fix?.let { it.elapsedMs>state.fix.elapsedMs }==true) {
            RoadDecisionFlight.recorder.record(FlightStage.REJECTED,state,"stale publication rejected",SystemClock.elapsedRealtime());return
        }
        publish(state,"state published")
    }
    private fun publish(state: DriveState,cause: String) {
        // Capture before StateFlow conflation; no UI collector owns the history.
        RoadDecisionFlight.recorder.record(FlightStage.PUBLISHED,state,cause,SystemClock.elapsedRealtime())
        mutable.value=state
        // Service-owned audio observes every publication, before UI conflation and without waiting for IO.
        publicationListeners.toList().forEach { it(state) }
    }

    @Synchronized fun expirePending(now: Long) {
        val current=mutable.value
        if(current.limitMph==null || current.limitDecision?.assumed!=true && current.limitPresentation?.assumed!=true ||
            PendingDrivingEvidence.anchor(current)?.let { now-it.elapsedMs>2000 }!=true) return
        publish(current.copy(limitMph=null,limitDecision=null,limitPresentation=null,road=null,alert=null,pendingConfirmedLimit=false,
            pendingLimitAnchor=null,pendingLimitDistanceM=0.0,upcoming=null,tooEarlyAvailable=false,boundaryAvailable=false,
            alertPositionFresh=false),"pending expired")
    }
    @Synchronized fun expireTransition(now: Long) {
        val current=mutable.value
        if(current.limitPresentation?.changingUntilElapsedMs?.let { now>=it }!=true) return
        publish(current.copy(limitMph=null,limitPresentation=LimitDecision(null,reason="Unavailable: transition presentation expired"),upcoming=null),"transition expired")
    }
    /** Location ownership remains in [DrivingService]; projection consumers get every useful speed promptly. */
    @Synchronized fun publishLocationSpeed(speedMph: Double?, fix: Fix, mockFix: Boolean = false) {
        if(mutable.value.fix?.let { it.elapsedMs>=fix.elapsedMs }==true) {
            RoadDecisionFlight.recorder.record(FlightStage.REJECTED,DriveState(fix=fix,speedMph=speedMph),"gps rejected",SystemClock.elapsedRealtime());return
        }
        RoadDecisionFlight.recorder.record(FlightStage.GPS,DriveState(active=true,fix=fix,speedMph=speedMph),"gps accepted",SystemClock.elapsedRealtime())
        // The displayed previous limit is pending fresh matching, never usable as a correction
        // target or a numeric warning for this new position.
        val prior=mutable.value
        val fits=PendingDrivingEvidence.fits(prior,fix)
        val pendingLimit=prior.limitMph.takeIf { fits }
        publish(prior.copy(active = true, speedMph = speedMph, fix = fix, mockFix = mockFix,limitMph=pendingLimit,
            road=prior.road.takeIf { fits },sourceLimitMph=prior.sourceLimitMph.takeIf { fits },
            pendingConfirmedLimit=fits && (prior.limitDecision?.assumed==false || prior.pendingConfirmedLimit),
            pendingLimitAnchor=PendingDrivingEvidence.anchor(prior).takeIf { fits },
            pendingLimitDistanceM=if(fits) PendingDrivingEvidence.distance(prior)+Geo.distance(prior.fix!!.point,fix.point) else 0.0,
            alert=prior.alert?.takeIf { fits }?.let { it.copy(distanceM=Geo.distance(fix.point,it.camera.point)) },
            overspeed=false,upcoming=null,tooEarlyAvailable=false,boundaryAvailable=false,
            alertPositionFresh=fits && prior.alertPositionFresh,
            limitDecision=prior.limitDecision?.takeIf { pendingLimit!=null }?.copy(assumed=true,reason=PendingDrivingEvidence.reason),
            limitPresentation=prior.limitPresentation?.takeIf { it.changing && it.changingUntilElapsedMs?.let { at -> fix.elapsedMs<at }==true }
                ?: prior.limitDecision?.takeIf { pendingLimit!=null }?.copy(assumed=true,reason=PendingDrivingEvidence.reason)),"pending GPS matching")
    }
}

class DrivingService : Service(), LocationListener {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var locationManager: LocationManager
    private lateinit var db: CameraDb
    private lateinit var roads: RoadDb
    private lateinit var downloader: RoadDownload
    private lateinit var adaptiveDownloader: AdaptiveRoadDownloader
    private lateinit var roadRepository: DrivingRoadRepository
    private lateinit var regionalMatcher: RegionalPackMatcher
    /** 0.4.0's fallback client is deliberately owned by this existing service, never by Auto. */
    private lateinit var speedBuddyRoadClient: SpeedBuddyRoadClient
    private val speedFilter = SpeedFilter()
    private val fixQueue = DrivingFixQueue()
    private var pendingLimitExpiry: Job?=null
    private val limitPipeline=DrivingLimitPipeline()
    private val matcher get()=limitPipeline.matcher
    private val limitEngine get()=limitPipeline.engine
    private lateinit var cameraVoice: CameraVoice
    private val limitVoiceGate = CurrentRoadVoice()
    private val voicePublication: (DriveState)->Unit = { state ->
        limitVoiceGate.onPublication(state,SystemClock.elapsedRealtime())
        if(Looper.myLooper()==Looper.getMainLooper()) cameraVoice.revalidate(currentRoadOnly=true)
        else Handler(Looper.getMainLooper()).post { if(!stopped) cameraVoice.revalidate(currentRoadOnly=true) }
    }
    private val sectionTracker = AverageSectionTracker()
    private val turnDetector = TurnLimitDetector()
    private var cameraRevision = -1L
    private var roadRevision = -1L
    private var mapCorrections: Map<String,RoadLimitCorrection> = emptyMap()
    private var effectiveCameras = emptyList<Camera>()
    private var lastMobilePrune = 0L
    private val detector = CameraApproachDetector(); private val overspeed = OverspeedGate()
    private val planner = RoadRefreshPlanner()
    private var coverage: Map<RoadTile,Long> = emptyMap()
    private var boundaries: List<BoundaryCorrection> = emptyList()
    private var overrides: List<RoadDb.Override> = emptyList()
    private var observations: List<BoundaryObservation> = emptyList()
    private var ready = false
    private var stopped = false
    private var stopStatus = "Driving mode stopped"
    private var fetching = false
    private var offline = false
    private var refreshDelayed = false
    private var budgetReached = false
    private var budgetUntil = 0L
    private var updatedAt = 0L
    private var generation = 0L
    private var localGeneration = -1L
    private var localAt = 0L
    private var localPoint: GeoPoint? = null
    private var local = LocalRoads(emptyList(),emptyList())
    private var regional = RegionalPackMatcher.Result(RoadProviderState.COVERAGE_UNAVAILABLE, null)
    private var lastLiveRoadRequestAt = 0L
    private var regionalFixElapsedMs: Long? = null
    private var liveRoadRequest: Job? = null
    private var liveRoadResponse: LiveRoadSample? = null
    private var liveRequestStatus = "Not requested"
    private var liveRetryAt = 0L
    private var liveFailures = 0
    private var rejectedLiveCredential: String? = null
    private var liveAuthBlocked=false
    private var userCameras = emptyList<Camera>()
    private var imported = emptyList<Camera>()
    private var importedCount = 0
    private var mapStatus = "Loading saved road data"
    private var roadRequestKind = "No request"
    private var roadSubdivisionLevel: Int? = null
    private var currentRegionStatus = "Idle"
    private var lastAlertId: String? = null
    private var tick: Job? = null
    private var processing: Job? = null
    private var feedbackJob: Job? = null
    private var feedbackMessage = ""
    private var feedbackAt = 0L
    override fun onBind(intent: Intent?) = null
    override fun onCreate() {
        super.onCreate(); locationManager = getSystemService(LOCATION_SERVICE) as LocationManager
        db = CameraDb(this); roads = RoadDb(this); downloader = RoadDownload(this); adaptiveDownloader=AdaptiveRoadDownloader(roads,downloader)
        speedBuddyRoadClient = SpeedBuddyRoadClient(credential = { getSharedPreferences("settings", Context.MODE_PRIVATE).getString("speedBuddyCredential", null) })
        roadRepository=DrivingRoadRepository(roads,OsmDataSource(this)::cachedRegional)
        regionalMatcher=RegionalPackMatcher(this)
        cameraVoice = CameraVoice(this) { signal(true,false) }
        DriveBus.addPublicationListener(voicePublication)
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    // Preserve the old extract as partial coverage. Never claim its 3 km box covers a full tile.
                    if (roads.readableDatabase.rawQuery("SELECT COUNT(*) FROM tiles",null).use { it.moveToFirst();it.getInt(0) } == 0) {
                        LegacyOsmCache(this@DrivingService).cached()?.let { old ->
                            if (old.roads.any { Geo.projection(old.center,it.points).first < 1500 })
                                roads.replace(RoadTileData(RoadTile.at(old.center),old.fetchedAt,old.roads,old.cameras,complete=false))
                        }
                    }
                }
                coverage = withContext(Dispatchers.IO) { roads.coverage() }
                boundaries = withContext(Dispatchers.IO) { roads.boundaries() }
                overrides = withContext(Dispatchers.IO) { roads.overrides() }
                observations=withContext(Dispatchers.IO) { roads.observations() }
                ready = true; mapStatus = "Saved road data ready"
                startProcessing()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                mapStatus = "Local road store unavailable: ${e.message}"
                Log.e("SpeedBuddy","Road cache initialization failed",e)
            }
        }
        val channel = NotificationChannel("drive", "Driving mode", NotificationManager.IMPORTANCE_LOW)
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(channel)
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "STOP") { stopSelf(); return START_NOT_STICKY }
        if (intent?.action in listOf("TOO_EARLY","CHANGED_NOW","STARTS_HERE","CANCEL_BOUNDARY","RESET_CORRECTIONS","RESET_ROAD","SET_LIMIT","SET_OVERRIDE")) {
            if (tick == null || !ready) { if (tick == null) stopSelf(); return START_NOT_STICKY }
            handleFeedback(intent!!)
            return START_NOT_STICKY
        }
        val stop = Intent(this, DrivingService::class.java).setAction("STOP")
        val pending = PendingIntent.getService(this, 1, stop, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notification = Notification.Builder(this, "drive").setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setOngoing(true).setContentTitle("Speed Buddy is active").setContentText("GPS speed and camera alerts")
            .addAction(Notification.Action.Builder(null, "Stop", pending).build())
            .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)).build()
        try {
            if (Build.VERSION.SDK_INT >= 29) startForeground(42, notification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
            else startForeground(42, notification)
        } catch (_: RuntimeException) {
            stopStatus="Driving mode needs location permission while the app is open"
            DriveBus.set(DriveState(status=stopStatus))
            stopSelf(); return START_NOT_STICKY
        }
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            stopStatus="Precise location required";DriveBus.set(DriveState(status = stopStatus)); stopSelf(); return START_NOT_STICKY
        }
        if (tick == null) {
            try { locationManager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, this, Looper.getMainLooper()) }
            catch (_: Exception) { stopStatus="GPS unavailable";DriveBus.set(DriveState(status = stopStatus)); stopSelf(); return START_NOT_STICKY }
            tick = scope.launch { while (isActive) { delay(1000); val state = DriveBus.state.value
                if (state.fix != null && SystemClock.elapsedRealtime() - state.fix.elapsedMs > 5000) {
                    speedFilter.current(SystemClock.elapsedRealtime()); matcher.reset(); limitEngine.reset()
                    DriveBus.set(state.copy(speedMph = null, limitMph = null, road = null, alert = null, upcoming = null, limitDecision=null,limitPresentation=null, turns=emptyList(), alertPositionFresh=false, averageSection=state.averageSection?.copy(remainingM=Double.NaN), tooEarlyAvailable = false, boundaryAvailable=false, awaitingBoundary = false, status = "GPS signal lost"))
                    if(state.status!="GPS signal lost") {
                        val receipt=LimitDiagnostics.snapshot("GPS signal lost",DriveBus.state.value)
                        withContext(Dispatchers.IO) { runCatching { roads.recordDiagnostic(receipt) }
                            .onFailure { Log.w("SpeedBuddy","GPS diagnostic could not be saved",it) } }
                    }
                }
                val settings=getSharedPreferences("settings",Context.MODE_PRIVATE)
                val wallNow=System.currentTimeMillis()
                if(wallNow-lastMobilePrune>=60_000) {
                    withContext(Dispatchers.IO) { MobileReportStore(db).prune(wallNow) };lastMobilePrune=wallNow
                }
                val visible=DriveBus.state.value
                visible.alert?.let { alert ->
                    val present=if(alert.camera.type==CameraType.MOBILE) withContext(Dispatchers.IO) {
                        val report=alert.camera.mobileReport!!
                        MobileReportStore(db).activeInBounds(report.point.lat-.00001,report.point.lon-.00001,
                            report.point.lat+.00001,report.point.lon+.00001,wallNow).any { it.id==report.id }
                    } else true
                    if(!present || !cameraEnabled(alert.camera,settings)) DriveBus.set(DriveBus.state.value.copy(
                        alert=null,decision=CameraDecision(null,null,false,"Camera warning ended")))
                }
                if(!fixedSpeedEnabled(settings) && DriveBus.state.value.averageSection!=null)
                    DriveBus.set(DriveBus.state.value.copy(averageSection=null))
                cameraVoice.revalidate();announceLimitIfReady(settings)
                val now = SystemClock.elapsedRealtime()
                DriveBus.expirePending(now);DriveBus.expireTransition(now)
                val current = DriveBus.state.value
                DriveBus.set(current.copy(roadDataStatus = roadStatus(now), tooEarlyAvailable = limitEngine.canReport(now),boundaryAvailable=limitEngine.canMarkBoundary(now),
                    correctionMessage=feedbackMessage.takeIf { now-feedbackAt in 0..6000 } ?: ""))
                current.fix?.takeIf { now-it.elapsedMs in 0..5000 && RegionalRefreshPolicy.permitsAfterLive(regional.state,liveRoadResponse?.state) }?.let { refresh(it) }
            } }
        }
        DriveBus.set(DriveBus.state.value.copy(active = true, status = "Waiting for GPS"))
        return START_NOT_STICKY
    }
    override fun onLocationChanged(location: Location) {
        val now = SystemClock.elapsedRealtime()
        val fix = Fix(GeoPoint(location.latitude, location.longitude), location.accuracy.toDouble(),
            if (location.hasSpeed()) location.speed.toDouble() else null,
            if (Build.VERSION.SDK_INT >= 26 && location.hasSpeedAccuracy()) location.speedAccuracyMetersPerSecond.toDouble() else null,
            if (location.hasBearing()) location.bearing.toDouble() else null, location.elapsedRealtimeNanos / 1_000_000)
        if (stopped || !fixQueue.accepts(fix,now)) {
            RoadDecisionFlight.recorder.record(FlightStage.REJECTED,DriveState(fix=fix),"gps rejected",now);return
        }
        @Suppress("DEPRECATION")
        val mockFix = if (Build.VERSION.SDK_INT >= 31) location.isMock else location.isFromMockProvider
        val speed = speedFilter.update(fix, now)
        fixQueue.offer(fix, speed, mockFix)
        if (!ready) {
            RoadDecisionFlight.recorder.record(FlightStage.GPS,DriveState(active=true,fix=fix,speedMph=speed),"gps accepted",now)
            DriveBus.set(DriveBus.state.value.copy(active=true,speedMph=speed,fix=fix,mockFix=mockFix,status="Loading saved road data",mapStatus=mapStatus))
            return
        }
        DriveBus.publishLocationSpeed(speed, fix, mockFix)
        schedulePresentationExpiry()
        startProcessing()
    }
    private fun schedulePresentationExpiry() {
        pendingLimitExpiry?.cancel()
        val state=DriveBus.state.value
        val deadline=state.limitPresentation?.changingUntilElapsedMs ?:
            PendingDrivingEvidence.anchor(state)?.takeIf { state.limitDecision?.assumed==true || state.limitPresentation?.assumed==true }?.elapsedMs?.plus(2001)
        if(deadline!=null) pendingLimitExpiry=scope.launch {
            delay((deadline-SystemClock.elapsedRealtime()).coerceAtLeast(0))
            val now=SystemClock.elapsedRealtime();DriveBus.expirePending(now);DriveBus.expireTransition(now)
        }
    }
    private fun startProcessing() {
        if (processing?.isActive == true) return
        processing = scope.launch {
            while(isActive) {
                val frame=fixQueue.takeWhenReady(ready) ?: break
                processFix(frame)
            }
        }
    }
    private suspend fun processFix(frame: DrivingFixQueue.Frame) {
        val fix=frame.fix;val speed=frame.speedMph
        val now=SystemClock.elapsedRealtime()
        if(!fixQueue.current(fix,now)) return
        try {
            val wallNow = System.currentTimeMillis()
            // Geometry and directional matching belong to this GPS frame, even while
            // reusable legacy road/camera candidates remain within their cache window.
            val freshRegional=withContext(Dispatchers.IO) { regionalMatcher.match(fix) }
            if(!fixQueue.current(fix,SystemClock.elapsedRealtime())) {
                RoadDecisionFlight.recorder.record(FlightStage.REJECTED,DriveState(fix=fix,road=freshRegional.match,
                    roadData=RoadDataDiagnostics("Regional offline",freshRegional.state.name)),"regional superseded",SystemClock.elapsedRealtime(),freshRegional.generation);return
            }
            regional=freshRegional;regionalFixElapsedMs=fix.elapsedMs
            if (localGeneration != generation || cameraRevision!=OwnerDataRevision.cameras || now-localAt > 5000 || localPoint?.let { Geo.distance(it,fix.point)>150 } != false) {
                val snapshot = readCurrentOwnerSnapshot({OwnerDataRevision.cameras}) { withContext(Dispatchers.IO) {
                    val nearby=runCatching { roadRepository.nearby(fix.point,RoadTile.at(fix.point) in coverage) }
                        .getOrElse { Log.w("SpeedBuddy","Optional legacy geometry unavailable",it);LocalRoads(emptyList(),emptyList()) }
                    val personal = db.userCameras()
                    val lufop = db.importedNearby(fix.point)
                    val count = db.importedInfo()?.count ?: 0
                    val effective=db.effectiveInBounds(fix.point.lat-.015,fix.point.lon-.025,
                        fix.point.lat+.015,fix.point.lon+.025,nearby.cameras)
                    listOf(nearby,personal,lufop,count,effective)
                } }
                if(!fixQueue.current(fix,SystemClock.elapsedRealtime())) return
                if(snapshot==null) { fixQueue.retry(frame);return }
                val result=snapshot.second
                @Suppress("UNCHECKED_CAST")
                run { local = result[0] as LocalRoads;userCameras = result[1] as List<Camera>;imported = result[2] as List<Camera>;importedCount = result[3] as Int;effectiveCameras=result[4] as List<Camera> }
                localPoint=fix.point;localAt=now;localGeneration=generation;cameraRevision=snapshot.first
            }
            if(roadRevision!=OwnerDataRevision.roads) {
                val loadedRevision=OwnerDataRevision.roads
                val ownerData=withContext(Dispatchers.IO) { Triple(db.roadCorrections().associateBy { it.id },roads.overrides(),roads.boundaries()) }
                if(!fixQueue.current(fix,SystemClock.elapsedRealtime())) return
                val savedObservations=withContext(Dispatchers.IO) { roads.observations() }
                if(!fixQueue.current(fix,SystemClock.elapsedRealtime())) return
                if(loadedRevision!=OwnerDataRevision.roads) { fixQueue.retry(frame);return }
                mapCorrections=ownerData.first;overrides=ownerData.second;boundaries=ownerData.third
                observations=savedObservations
                if(roadRevision>=0) limitEngine.reset()
                roadRevision=loadedRevision
            }
            val decisionAt=SystemClock.elapsedRealtime()
            if (!fixQueue.current(fix,decisionAt)) return
            // State transitions and picker plans share the service's main-thread owner.
            val mayRequestLive=regional.state in setOf(RoadProviderState.COVERAGE_UNAVAILABLE,RoadProviderState.SERVICE_UNAVAILABLE)
            val requestCredential=getSharedPreferences("settings",Context.MODE_PRIVATE).getString("speedBuddyCredential",null)
            val liveRoadState=liveRoadResponse?.takeIf { mayRequestLive }?.forFix(fix)
            if(mayRequestLive && fix.bearing!=null && fix.accuracyM in 1.0..100.0 &&
                liveRoadRequest?.isActive!=true && decisionAt>=liveRetryAt && decisionAt-lastLiveRoadRequestAt>=1_000 &&
                !(liveAuthBlocked && rejectedLiveCredential==requestCredential)) {
                lastLiveRoadRequestAt=decisionAt
                liveRequestStatus="Request in flight"
                val previousWayId=DriveBus.state.value.road?.road?.id?.substringAfterLast('/')?.toLongOrNull()
                // The network never holds up matching subsequent phone-owned GPS fixes.
                liveRoadRequest=scope.launch {
                    val response=withContext(Dispatchers.IO) {
                        runCatching { speedBuddyRoadClient.request(fix,previousWayId) }
                            .getOrElse { LiveRoadState(RoadProviderState.SERVICE_UNAVAILABLE,false,null,true,error=if(it is java.net.SocketTimeoutException) "Timeout" else "Transport unavailable") }
                    }
                    if(requestCredential!=getSharedPreferences("settings",Context.MODE_PRIVATE).getString("speedBuddyCredential",null)) return@launch
                    liveRequestStatus=response.error ?: response.state.name
                    if(response.error in setOf("HTTP 401","HTTP 403","Credential missing")) { liveAuthBlocked=true;rejectedLiveCredential=requestCredential }
                    else liveAuthBlocked=false
                    liveFailures=if(response.state==RoadProviderState.SERVICE_UNAVAILABLE) (liveFailures+1).coerceAtMost(5) else 0
                    liveRetryAt=SystemClock.elapsedRealtime()+if(response.error=="HTTP 429") 5_000 else if(liveFailures>0) (1_000L shl (liveFailures-1)).coerceAtMost(30_000) else 1_000
                    // Store scoped evidence; re-evaluate ONLY the latest frame and its fresh geometry.
                    liveRoadResponse=LiveRoadSample(fix,response)
                    val latest=DriveBus.state.value.fix
                    if(latest!=null && liveRoadResponse?.forFix(latest)!=null) {
                        val state = DriveBus.state.value
                        fixQueue.retry(DrivingFixQueue.Frame(latest, state.speedMph, state.mockFix))
                        startProcessing()
                    }
                }
            }
            val evaluatedAt=SystemClock.elapsedRealtime()
            if(!fixQueue.current(fix,evaluatedAt)) return
            val evaluated=limitPipeline.evaluate(fix,local.roads.map { it.road },overrides,mapCorrections,boundaries,observations,evaluatedAt,wallNow,regional,liveRoadState)
            val result=evaluated.copy(roadData=evaluated.roadData.copy(liveRequestStatus=liveRequestStatus,liveSampleElapsedMs=liveRoadResponse?.fix?.elapsedMs))
            val road=result.road;val source=result.source;val decision=result.decision;val limit=result.presentation.mph
            val correctedRoads=result.contextualRoads
            val upcoming=result.upcoming
            val settings = getSharedPreferences("settings",Context.MODE_PRIVATE)
            val publicCameras=local.cameras
            val importedNearby=imported.filterNot { candidate -> publicCameras.any { it.type==candidate.type && Geo.distance(it.point,candidate.point)<25 } }
            val enabled=effectiveCameras.filter { result.geometryComplete && cameraEnabled(it,settings) }
            val tolerance=settings.getInt("tolerance",2)
            val alertLimit=limit.takeUnless { decision.assumed }
            val (alert,cameraDecision)=detector.evaluate(fix,road,enabled,speed,correctedRoads,wallNow,
                matchedRoadLimitMph=alertLimit,toleranceMph=tolerance)
            val section=if(fixedSpeedEnabled(settings)) sectionTracker.update(fix,road,local.averageSections) else null
            val turns=if(result.geometryComplete) turnDetector.detect(fix,road,limit,correctedRoads) else emptyList()
            val overspeedSignal=settings.getBoolean("overspeed",false) && overspeed.update(speed,alertLimit,tolerance)
            val age=local.roads.firstOrNull { it.road.id==road?.road?.id }?.let { (wallNow-it.fetchedAt).coerceAtLeast(0) }
            val wanted=RoadTiles.covering(fix.point)
            DriveBus.set(DriveState(active=true,speedMph=speed,limitMph=limit,fix=fix,mockFix=frame.mockFix,road=road,alert=alert,decision=cameraDecision,
                dataAgeMs=age,status=when { speed==null -> "GPS speed unavailable";limit==null -> "Road limit unknown";else -> "" },
                overspeed=settings.getBoolean("overspeed",false) && overspeed.isOver(speed,alertLimit,tolerance),mapStatus=mapStatus,
                upcoming=upcoming,publicCameraCount=publicCameras.size,userCameraCount=userCameras.size,importedCameraCount=importedCount,importedNearbyCount=importedNearby.size,
                turns=turns,alertPositionFresh=fix.accuracyM<=35,averageSection=section,roadDataStatus=roadStatus(now),limitDecision=decision,limitPresentation=result.presentation,sourceLimitMph=source,tooEarlyAvailable=limitEngine.canReport(evaluatedAt),awaitingBoundary=limitEngine.pendingFeedback,
                coverageTiles=wanted.count { it in coverage },targetTiles=wanted.size,roadCacheRevision=generation,boundaryAvailable=limitEngine.canMarkBoundary(evaluatedAt),
                correctionMessage=feedbackMessage.takeIf { now-feedbackAt in 0..6000 } ?: "",
                roadRequestKind=roadRequestKind,subdivisionLevel=roadSubdivisionLevel,currentRegionStatus=currentRegionStatus,completedRoadRegions=coverage.size).let(result::applyTo))
            schedulePresentationExpiry()
            val diagnostic=LimitDiagnostics.snapshot("decision",DriveBus.state.value,transition=limitEngine.transitionEvidence())
            withContext(Dispatchers.IO) { runCatching { roads.recordDiagnostic(diagnostic) }.onFailure { Log.w("SpeedBuddy","Decision diagnostic could not be saved",it) } }
            if(!fixQueue.current(fix,SystemClock.elapsedRealtime())) return
            cameraVoice.revalidate()
            val warning=alert?.warning
            if(alert!=null && warning!=null) {
                cameraVoice.play(CameraAudioCue.from(alert.camera,warning,settings.getBoolean("cameraSound",true)),
                    relevant={ cameraCueRelevant(CameraEncounters.key(alert.camera),false,warning.limitMph) },
                    voiceAllowed={ settings.getBoolean("cameraSound",true) && currentCameraLimit()==warning.limitMph &&
                        (!warning.speeding || cameraCueRelevant(CameraEncounters.key(alert.camera),true,warning.limitMph)) })
                signal(false,settings.getBoolean("vibrate",true))
            }
            announceLimitIfReady(settings)
            val cameraLimit=alert?.let { CameraLimits.resolve(it.camera,road,alertLimit) }
            val cameraCoversSpeeding=cameraLimit!=null && speed!=null && speed>cameraLimit+tolerance.coerceAtLeast(0)
            if(overspeedSignal && !cameraCoversSpeeding && warning?.doubleBeep!=true) signal(true,settings.getBoolean("vibrate",true))
            if (RegionalRefreshPolicy.permitsAfterLive(regional.state,liveRoadResponse?.state)) refresh(fix)
        } catch(e: Exception) {
            if(e is CancellationException) throw e
            Log.e("SpeedBuddy","Local road decision failed",e)
            if(!fixQueue.current(fix,SystemClock.elapsedRealtime())) return
            // Lookup failures use the same bounded geometry/heading continuity as
            // an empty match; never publish Unknown merely as the catch default.
            val fallback=runCatching {
                limitPipeline.evaluate(fix,emptyList(),overrides,mapCorrections,boundaries,observations,
                    SystemClock.elapsedRealtime(),System.currentTimeMillis())
            }.getOrElse {
                DriveLimitResult(fix,null,null,LimitDecision(null,reason="Unavailable: local decision failure; continuity could not be evaluated"),null)
            }.let { it.copy(decision=it.decision.copy(reason=it.decision.reason+"; local road lookup failed")) }
            DriveBus.set(fallback.applyTo(DriveBus.state.value).copy(speedMph=speed,mockFix=frame.mockFix,alert=null,
                decision=CameraDecision(null,null,false,"Local road lookup failed"),
                overspeed=false,alertPositionFresh=false,turns=emptyList(),mapStatus="Local decision failure: ${e.message}"))
            schedulePresentationExpiry()
            val receipt=LimitDiagnostics.snapshot("lookup failure",DriveBus.state.value,transition=limitEngine.transitionEvidence())
            withContext(Dispatchers.IO) { runCatching { roads.recordDiagnostic(receipt) }
                .onFailure { Log.w("SpeedBuddy","Failure diagnostic could not be saved",it) } }
        }
    }
    private fun roadStatus(now: Long): String = when {
        fetching -> "Updating road data…"
        offline -> if(local.roads.isEmpty()) "Offline • no saved roads here" else "Offline • using saved road data"
        refreshDelayed -> "Using saved road data"
        now-updatedAt in 0..5000 && updatedAt>0 -> "Road data updated"
        budgetReached -> "Saved road data • coverage update paused"
        else -> ""
    }
    private fun refresh(fix: Fix) {
        if(budgetReached && System.currentTimeMillis() >= budgetUntil) budgetReached=false
        if(!ready || fetching || stopped || budgetReached) return
        val target=planner.next(fix,coverage,System.currentTimeMillis()) ?: return
        fetching=true;planner.attempted(System.currentTimeMillis());mapStatus="Updating tile ${target.id}"
        roadRequestKind="Normal tile";roadSubdivisionLevel=target.level;currentRegionStatus="Downloading"
        DriveBus.set(DriveBus.state.value.copy(roadRequestKind=roadRequestKind,subdivisionLevel=roadSubdivisionLevel,currentRegionStatus=currentRegionStatus))
        scope.launch {
            try {
                val result=withContext(Dispatchers.IO) {
                    if(!downloader.permitted()) return@withContext null
                    val before=roads.coverage()
                    // The current tile gets its exact current-position child first. A
                    // small ahead prefetch has no current point inside it, so use its
                    // centre rather than accidentally subdividing the wrong quadrant.
                    val priorityPoint=fix.point.takeIf(target::contains) ?: target.center
                    val fetched=adaptiveDownloader.fetch(target,priorityPoint);ensureActive()
                    RoadCacheUpdater(roads).store(fetched.data)
                    val here=RoadTile.at(fix.point)
                    val protected=buildSet { for(y in here.y-1..here.y+1) for(x in here.x-1..here.x+1) add(RoadTile(y,x)) }
                    roads.cleanup(protected)
                    Triple(roads.coverage(),before.keys-roads.coverage().keys,fetched)
                }
                if(result==null) { budgetReached=true;budgetUntil=(System.currentTimeMillis()/86_400_000+1)*86_400_000;mapStatus="Daily public-provider allowance reached; saved data retained" }
                else { coverage=result.first
                    if(result.second.isNotEmpty()) planner.retentionLimited(fix.point)
                    generation++;offline=false;refreshDelayed=false;updatedAt=SystemClock.elapsedRealtime();planner.succeeded()
                    val detail=if(result.third.subdivisionLevel>0) "subdivided child ${result.third.requested.id} (level ${result.third.subdivisionLevel})" else "normal tile ${target.id}"
                    mapStatus="Saved $detail; ${coverage.size} completed regions available"
                    roadRequestKind=if(result.third.subdivisionLevel>0) "Subdivided child" else "Normal tile";roadSubdivisionLevel=result.third.subdivisionLevel;currentRegionStatus="Complete"
                    DriveBus.set(DriveBus.state.value.copy(roadRequestKind=roadRequestKind,subdivisionLevel=roadSubdivisionLevel,currentRegionStatus=currentRegionStatus,completedRoadRegions=coverage.size,mapStatus=mapStatus)) }
            } catch(e: Exception) {
                if(e is CancellationException) throw e
                offline=e is java.net.UnknownHostException || e is java.net.ConnectException || e is java.net.NoRouteToHostException
                refreshDelayed=true;planner.failed(System.currentTimeMillis());mapStatus="Refresh failed; retained saved data: ${e.message?.take(100)}"
                currentRegionStatus="Failed"
                DriveBus.set(DriveBus.state.value.copy(currentRegionStatus=currentRegionStatus,mapStatus=mapStatus))
                Log.w("SpeedBuddy",mapStatus,e)
            } finally { fetching=false }
        }
    }
    private fun handleFeedback(intent: Intent) {
        val state=DriveBus.state.value
        val fix=state.fix ?: return
        val now=SystemClock.elapsedRealtime()
        if(now-fix.elapsedMs !in 0..5000 || feedbackJob?.isActive==true) return
        if(intent.action!="RESET_CORRECTIONS" && state.roadDecisionElapsedMs!=fix.elapsedMs) {
            feedback("Waiting for a fresh road match. Tap again when safely stopped.");return
        }
        if(intent.action in listOf("SET_LIMIT","STARTS_HERE","TOO_EARLY") &&
            intent.getStringExtra("road")!=state.road?.road?.id) { feedback("Road changed. Tap the sign again.");return }
        when(intent.action) {
            "TOO_EARLY" -> if(limitEngine.tooEarly(fix,now)) {
                val d=limitEngine.decide(fix,state.road,state.sourceLimitMph,null,boundaries.map(RoadIdentity::boundary),now)
                DriveBus.set(state.copy(limitMph=d.mph,limitDecision=d,limitPresentation=d,pendingLimitAnchor=null,pendingLimitDistanceM=0.0,tooEarlyAvailable=false,awaitingBoundary=true,upcoming=d.upcoming))
            }
            "CANCEL_BOUNDARY" -> { limitEngine.cancelFeedback();DriveBus.set(state.copy(awaitingBoundary=false,tooEarlyAvailable=false)) }
            "CHANGED_NOW","STARTS_HERE" -> {
                if(intent.getStringExtra("road")?.let { it!=state.road?.road?.id } == true) { feedback("Road changed. Tap the sign again.");return }
                if(intent.action=="STARTS_HERE" && intent.getIntExtra("mph",OWNER_UNKNOWN)!=state.sourceLimitMph) {
                    feedback("Limit changed. Tap the sign again.");return
                }
                val correction=limitEngine.startsHere(fix,now) ?: run { feedback("Wait for a clear road and GPS match.");return }
                feedbackJob=scope.launch {
                    try {
                        withContext(Dispatchers.IO) { roads.saveBoundary(correction) }
                        boundaries=withContext(Dispatchers.IO) { roads.boundaries() };limitEngine.feedbackSaved()
                        applyLiveCorrections()
                        feedback("Limit starts here • saved")
                    } catch(e: Exception) { if(e is CancellationException) throw e;Log.w("SpeedBuddy","Boundary could not be saved",e);feedback("Could not save. Try again when stopped.") }
                }
            }
            "SET_LIMIT","RESET_CORRECTIONS","RESET_ROAD","SET_OVERRIDE" -> {
                if(intent.action!="SET_LIMIT" && (state.speedMph ?: Double.MAX_VALUE)>=5) return
                val road=state.road?.road
                if(intent.action!="RESET_CORRECTIONS" && (road==null || fix.bearing==null)) {
                    val receipt=LimitDiagnostics.snapshot("unmatched correction",state,intent.getIntExtra("mph",OWNER_UNKNOWN),transition=limitEngine.transitionEvidence())
                    scope.launch(Dispatchers.IO) { runCatching { roads.recordDiagnostic(receipt) } }
                    feedback(unmatchedCorrectionMessage())
                    return
                }
                val selected=intent.getIntExtra("mph",OWNER_UNKNOWN)
                val plan=if(intent.action in listOf("SET_LIMIT","SET_OVERRIDE")) limitEngine.planSelection(fix,state.road,state.sourceLimitMph,
                    selected,intent.getStringExtra("road") ?: road!!.id,now,System.currentTimeMillis(),observations.map(RoadIdentity::observation),
                    directionSpecific=intent.getBooleanExtra("directionSpecific",false) || intent.action=="SET_OVERRIDE") else null
                if(intent.action in listOf("SET_LIMIT","SET_OVERRIDE") && plan==null) {
                    val receipt=LimitDiagnostics.snapshot("rejected correction",state,selected,transition=limitEngine.transitionEvidence())
                    scope.launch(Dispatchers.IO) { runCatching { roads.recordDiagnostic(receipt) } }
                    feedback("Road or GPS changed. Tap the sign again.");return
                }
                val receipt=LimitDiagnostics.snapshot("correction",state,selected,plan,limitEngine.transitionEvidence())
                feedbackJob=scope.launch {
                    try {
                        withContext(Dispatchers.IO) {
                            if(intent.action=="RESET_CORRECTIONS") roads.resetCorrections()
                            else if(intent.action=="RESET_ROAD") roads.setOverride(road!!.id,fix.bearing!!,null)
                            else roads.saveSelection(plan!!,receipt)
                        }
                        boundaries=withContext(Dispatchers.IO) { roads.boundaries() };overrides=withContext(Dispatchers.IO) { roads.overrides() }
                        observations=withContext(Dispatchers.IO) { roads.observations() }
                        limitPipeline.acceptSavedSelection(plan)
                        // Never overwrite a newer road fix with the saved picker target.
                        applyLiveCorrections()
                        feedback(plan?.message ?: "Corrections reset")
                    } catch(e: Exception) { if(e is CancellationException) throw e;Log.w("SpeedBuddy","Correction update failed",e);feedback("Could not save. Try again when stopped.") }
                }
            }
        }
    }
    private fun feedback(message: String) {
        feedbackMessage=message;feedbackAt=SystemClock.elapsedRealtime()
        DriveBus.set(DriveBus.state.value.copy(correctionMessage=message))
    }
    private fun applyLiveCorrections() {
        val live=DriveBus.state.value
        val current=live.fix
        val now=SystemClock.elapsedRealtime()
        if(current==null || now-current.elapsedMs !in 0..5000) {
            DriveBus.set(live.copy(limitMph=null,limitDecision=null,limitPresentation=null,upcoming=null,awaitingBoundary=false,boundaryAvailable=false,tooEarlyAvailable=false))
            return
        }
        // A correction save must not reapply the last regional match to a newer GPS frame.
        // The queued fresh frame will pick up the newly loaded owner records.
        if(regionalFixElapsedMs!=current.elapsedMs) return
        val result=limitPipeline.evaluate(current,local.roads.map { it.road },overrides,mapCorrections,boundaries,observations,now,System.currentTimeMillis(),regional)
        DriveBus.set(result.applyTo(live).copy(awaitingBoundary=false,boundaryAvailable=false,tooEarlyAvailable=false))
    }
    private fun fixedSpeedEnabled(settings: android.content.SharedPreferences) = CameraAlertPolicy.enabled(
        CameraType.AVERAGE,settings.getBoolean("fixedCamera",true),settings.getBoolean("mobileCamera",true),
        settings.getBoolean("speedCamera",true),settings.getBoolean("redCamera",true))
    private fun cameraCueRelevant(id: String, speeding: Boolean, limit: Int?): Boolean {
        val live = DriveBus.state.value
        val settings = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val fresh = live.active && live.alertPositionFresh && live.fix?.let {
            SystemClock.elapsedRealtime() - it.elapsedMs in 0..5_000
        } == true
        return CameraCueValidity.relevant(live.alert, live.speedMph, fresh,
            live.alert?.let { cameraEnabled(it.camera, settings) } == true,
            id, speeding, limit, settings.getInt("tolerance", 2), System.currentTimeMillis(),
            currentLimit = currentCameraLimit())
    }
    private fun currentCameraLimit(): Int? {
        val live = DriveBus.state.value
        return PendingDrivingEvidence.cameraLimit(live,SystemClock.elapsedRealtime())
    }
    private fun announceLimitIfReady(settings: android.content.SharedPreferences) {
        val current = DriveBus.state.value
        val ticket=limitVoiceGate.update(current,SystemClock.elapsedRealtime(),cameraVoice.busy,settings.getBoolean("limitVoice",true))
        if(ticket!=null) cameraVoice.playTracked(CameraAudioCue("Speed limit ${ticket.mph} miles per hour.",false,
            ticket.mph,LimitSpeechCategory.CURRENT,ticket.source),
            relevant={ PendingDrivingEvidence.limitSpeechRelevant(DriveBus.state.value,ticket.mph,SystemClock.elapsedRealtime()) },
            voiceAllowed={ settings.getBoolean("limitVoice",true) },ticket=ticket)
    }
    private fun cameraEnabled(camera: Camera, settings: android.content.SharedPreferences) = CameraAlertPolicy.enabled(
        camera.type,settings.getBoolean("fixedCamera",true),settings.getBoolean("mobileCamera",true),
        settings.getBoolean("speedCamera",true),settings.getBoolean("redCamera",true))
    private fun signal(sound: Boolean, vibration: Boolean) {
        if (sound) runCatching {
            ToneGenerator(AudioManager.STREAM_NOTIFICATION, 75).also { tone ->
                try {
                    tone.startTone(ToneGenerator.TONE_PROP_BEEP, 250)
                    Handler(Looper.getMainLooper()).postDelayed({ runCatching { tone.release() } }, 450)
                } catch (error: Exception) { tone.release(); throw error }
            }
        }.onFailure { Log.w("SpeedBuddy", "Sound alert unavailable", it) }
        if (vibration) runCatching {
            val vibrator = getSystemService(VIBRATOR_SERVICE) as Vibrator
            if (vibrator.hasVibrator()) vibrator.vibrate(VibrationEffect.createOneShot(220, VibrationEffect.DEFAULT_AMPLITUDE))
        }.onFailure { Log.w("SpeedBuddy", "Vibration alert unavailable", it) }
    }
    override fun onDestroy() {
        stopped=true;DriveBus.removePublicationListener(voicePublication)
        limitVoiceGate.close(DriveBus.state.value,SystemClock.elapsedRealtime())
        tick?.cancel();cameraVoice.close();scope.cancel();locationManager.removeUpdates(this)
        // Blocking HTTP/database work may still be unwinding. Close after all children finish.
        CoroutineScope(Dispatchers.IO).launch { scope.coroutineContext[Job]?.join();db.close();roads.close() }
        DriveBus.set(DriveState(status = stopStatus)); super.onDestroy()
    }
}
