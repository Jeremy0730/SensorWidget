package com.lonny.sensorwidget

import android.annotation.SuppressLint
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CenterFocusStrong
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.LineString
import org.maplibre.geojson.Point

/** What a "find my way back" walk puts on the map, in the track frame; [geo] places that frame on the earth. */
data class WayGeoData(
    val geo: GeoRef,
    val trail: List<WPt>,
    val back: List<WPt>,
    val route: List<RPt>,
    val marks: List<Mark>,
    /** Where the walker is now (live), or null. */
    val me: Pair<Double, Double>?,
)

val WayOutColor = Color(0xFF1A73E8)
val WayBackColor = Color(0xFFE91E63)
val WayRouteColor = Color(0xFF00A3A3)
val WayMarkColor = Color(0xFFFF9500)
val WayStartColor = Color(0xFF34C759)
val WayMeColor = Color(0xFFFF3B30)

private fun hex(c: Color) = "#%06x".format(c.toArgb() and 0xFFFFFF)

private class GeoHolder {
    var map: MapLibreMap? = null
    var ready = false
    var data: WayGeoData? = null
    var fitted = false
    /** Live: bring the walker back into view when they walk off it, until the user moves the map. */
    var following = true
    var lastRender = 0L
    var scheduled = false
}

/**
 * The walk on an OpenFreeMap street map (no API key; without a connection only the lines show): path out, path
 * back, the guided route, landmarks, start and (live) the walker. Fitted to the whole walk first; live, the camera
 * follows the walker only when they leave the view. The button fits the whole walk again.
 */
@SuppressLint("ClickableViewAccessibility")
@Composable
fun WayGeoMap(data: WayGeoData, live: Boolean, modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    val dark = isSystemInDarkTheme()
    val holder = remember { GeoHolder() }
    @Suppress("DEPRECATION")
    val lifecycle = androidx.compose.ui.platform.LocalLifecycleOwner.current.lifecycle

    val mapView = remember {
        MapLibre.getInstance(ctx)
        MapView(ctx).apply {
            onCreate(null)
            setOnTouchListener { v, e ->
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> v.parent?.requestDisallowInterceptTouchEvent(true)
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.parent?.requestDisallowInterceptTouchEvent(false)
                }
                false
            }
            val view = this
            getMapAsync { map ->
                holder.map = map
                map.addOnCameraMoveStartedListener { reason ->
                    if (reason == MapLibreMap.OnCameraMoveStartedListener.REASON_API_GESTURE) holder.following = false
                }
                map.uiSettings.isRotateGesturesEnabled = false
                map.uiSettings.isTiltGesturesEnabled = false
                map.uiSettings.isLogoEnabled = false
                map.setStyle("https://tiles.openfreemap.org/styles/" + if (dark) "dark" else "liberty") { style ->
                    for (id in listOf("route", "out", "back", "marks", "start", "me")) style.addSource(GeoJsonSource(id))
                    fun line(id: String, c: Color, w: Float, op: Float) = LineLayer(id, id).withProperties(
                        PropertyFactory.lineColor(hex(c)), PropertyFactory.lineWidth(w), PropertyFactory.lineOpacity(op),
                        PropertyFactory.lineCap(Property.LINE_CAP_ROUND), PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND))
                    fun dot(id: String, c: Color, r: Float) = CircleLayer(id, id).withProperties(
                        PropertyFactory.circleRadius(r), PropertyFactory.circleColor(hex(c)),
                        PropertyFactory.circleStrokeColor("#ffffff"), PropertyFactory.circleStrokeWidth(2f))
                    style.addLayer(line("route", WayRouteColor, 8f, 0.45f))
                    style.addLayer(line("out", WayOutColor, 4f, 0.9f))
                    style.addLayer(line("back", WayBackColor, 4f, 0.9f))
                    style.addLayer(dot("marks", WayMarkColor, 5f))
                    style.addLayer(dot("start", WayStartColor, 7f))
                    style.addLayer(dot("me", WayMeColor, 7f))
                    holder.ready = true
                    draw(holder, live, view)
                }
            }
        }
    }

    DisposableEffect(lifecycle) {
        val obs = LifecycleEventObserver { _, e ->
            when (e) {
                Lifecycle.Event.ON_START -> mapView.onStart()
                Lifecycle.Event.ON_RESUME -> mapView.onResume()
                Lifecycle.Event.ON_PAUSE -> mapView.onPause()
                Lifecycle.Event.ON_STOP -> mapView.onStop()
                else -> {}
            }
        }
        lifecycle.addObserver(obs)
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) mapView.onStart()
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) mapView.onResume()
        onDispose {
            lifecycle.removeObserver(obs)
            mapView.onPause(); mapView.onStop(); mapView.onDestroy()
        }
    }

    Box(modifier) {
        AndroidView({ mapView }, Modifier.matchParentSize()) { holder.data = data; draw(holder, live, it) }
        FilledTonalIconButton(
            { holder.following = true; fit(holder, animate = true) },
            Modifier.align(Alignment.BottomEnd).padding(10.dp).size(44.dp),
            colors = IconButtonDefaults.filledTonalIconButtonColors(containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.9f)),
        ) { Icon(Icons.Rounded.CenterFocusStrong, null, tint = MaterialTheme.colorScheme.onSurface) }
    }
}

/** At most about once a second (the state changes many times a second while walking); the latest data always wins. */
private fun draw(h: GeoHolder, live: Boolean, view: View) {
    if (!h.ready) return
    val now = SystemClock.uptimeMillis()
    val wait = 800 - (now - h.lastRender)
    if (wait > 0) {
        if (!h.scheduled) { h.scheduled = true; view.postDelayed({ h.scheduled = false; draw(h, live, view) }, wait) }
        return
    }
    h.lastRender = now
    render(h, live)
}

private fun allPoints(d: WayGeoData): List<LatLng> {
    val g = d.geo
    val pts = ArrayList<LatLng>()
    for (p in d.trail) pts += LatLng(g.lat(p.y), g.lon(p.x))
    for (p in d.back) pts += LatLng(g.lat(p.y), g.lon(p.x))
    for (p in d.route) pts += LatLng(g.lat(p.y), g.lon(p.x))
    d.me?.let { pts += LatLng(g.lat(it.second), g.lon(it.first)) }
    pts += LatLng(g.lat(0.0), g.lon(0.0))
    return pts
}

private fun fit(h: GeoHolder, animate: Boolean) {
    val map = h.map ?: return
    val d = h.data ?: return
    val pts = allPoints(d)
    val b = LatLngBounds.Builder().includes(pts).build()
    // A walk of a few metres would zoom in absurdly: fit at least ~60 m.
    val u = if (b.latitudeSpan < 0.0005 && b.longitudeSpan < 0.0005) CameraUpdateFactory.newLatLngZoom(b.center, 18.0)
    else CameraUpdateFactory.newLatLngBounds(b, 48)
    if (animate) map.easeCamera(u, 500) else map.moveCamera(u)
}

private fun render(h: GeoHolder, live: Boolean) {
    val map = h.map ?: return
    val style = map.style ?: return
    val d = h.data ?: return
    val g = d.geo
    fun pt(x: Double, y: Double) = Point.fromLngLat(g.lon(x), g.lat(y))
    fun lineOf(xy: List<Pair<Double, Double>>) = if (xy.size < 2) FeatureCollection.fromFeatures(emptyList())
    else FeatureCollection.fromFeature(Feature.fromGeometry(LineString.fromLngLats(xy.map { pt(it.first, it.second) })))
    style.getSourceAs<GeoJsonSource>("route")?.setGeoJson(lineOf(d.route.map { it.x to it.y }))
    style.getSourceAs<GeoJsonSource>("out")?.setGeoJson(lineOf(d.trail.map { it.x to it.y }))
    style.getSourceAs<GeoJsonSource>("back")?.setGeoJson(lineOf(d.back.map { it.x to it.y }))
    style.getSourceAs<GeoJsonSource>("marks")?.setGeoJson(FeatureCollection.fromFeatures(d.marks.map { Feature.fromGeometry(pt(it.x, it.y)) }))
    style.getSourceAs<GeoJsonSource>("start")?.setGeoJson(Feature.fromGeometry(pt(0.0, 0.0)))
    style.getSourceAs<GeoJsonSource>("me")?.setGeoJson(
        d.me?.let { FeatureCollection.fromFeature(Feature.fromGeometry(pt(it.first, it.second))) } ?: FeatureCollection.fromFeatures(emptyList()))
    if (!h.fitted) { h.fitted = true; fit(h, animate = false); return }
    if (live && h.following) d.me?.let { (x, y) ->
        val here = LatLng(g.lat(y), g.lon(x))
        if (!map.projection.visibleRegion.latLngBounds.contains(here)) map.easeCamera(CameraUpdateFactory.newLatLng(here), 500)
    }
}
