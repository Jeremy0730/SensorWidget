package com.lonny.sensorwidget

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.LineString
import org.maplibre.geojson.Point

private class MapHolder {
    var map: MapLibreMap? = null
    var styleReady = false
    var pending: List<TrackPoint>? = null
    var fitted = false
}

/**
 * OpenFreeMap vector map (no API key) with the track drawn as segments coloured by speed.
 * [follow] keeps the camera on the latest point (live recording); otherwise the whole track is fitted once.
 */
@Composable
fun TrackMap(points: List<TrackPoint>, follow: Boolean, modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    val dark = isSystemInDarkTheme()
    val holder = remember { MapHolder() }
    @Suppress("DEPRECATION")
    val lifecycle = androidx.compose.ui.platform.LocalLifecycleOwner.current.lifecycle

    val mapView = remember {
        MapLibre.getInstance(ctx)
        MapView(ctx).apply {
            onCreate(null)
            getMapAsync { map ->
                holder.map = map
                map.uiSettings.isRotateGesturesEnabled = false
                map.uiSettings.isTiltGesturesEnabled = false
                map.uiSettings.isAttributionEnabled = true
                map.uiSettings.isLogoEnabled = false
                map.setStyle("https://tiles.openfreemap.org/styles/" + if (dark) "dark" else "liberty") { style ->
                    style.addSource(GeoJsonSource("track"))
                    style.addSource(GeoJsonSource("ends"))
                    style.addLayer(LineLayer("track-casing", "track").withProperties(
                        PropertyFactory.lineColor("#ffffff"), PropertyFactory.lineWidth(7f), PropertyFactory.lineOpacity(0.6f),
                        PropertyFactory.lineCap(Property.LINE_CAP_ROUND), PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND)))
                    style.addLayer(LineLayer("track-line", "track").withProperties(
                        PropertyFactory.lineColor(Expression.get("c")), PropertyFactory.lineWidth(4.5f),
                        PropertyFactory.lineCap(Property.LINE_CAP_ROUND), PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND)))
                    style.addLayer(CircleLayer("ends-dot", "ends").withProperties(
                        PropertyFactory.circleRadius(6f), PropertyFactory.circleColor(Expression.get("c")),
                        PropertyFactory.circleStrokeColor("#ffffff"), PropertyFactory.circleStrokeWidth(2f)))
                    holder.styleReady = true
                    if (holder.pending.isNullOrEmpty() && follow) lastKnown(ctx)?.let {
                        map.moveCamera(CameraUpdateFactory.newLatLngZoom(it, 15.0))
                    }
                    holder.pending?.let { render(holder, it, follow) }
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

    AndroidView({ mapView }, modifier) {
        holder.pending = points
        if (holder.styleReady) render(holder, points, follow)
    }
}

@android.annotation.SuppressLint("MissingPermission")
private fun lastKnown(ctx: android.content.Context): LatLng? {
    if (!Locator.hasPermission(ctx)) return null
    val lm = ctx.getSystemService(android.location.LocationManager::class.java)
    return listOf(android.location.LocationManager.GPS_PROVIDER, android.location.LocationManager.NETWORK_PROVIDER,
        android.location.LocationManager.FUSED_PROVIDER)
        .mapNotNull { p -> runCatching { lm.getLastKnownLocation(p) }.getOrNull() }
        .maxByOrNull { it.time }?.let { LatLng(it.latitude, it.longitude) }
}

private fun speedColor(f: Float): String {
    // green → yellow → red as speed rises (relative to the track's own range)
    val stops = listOf(0f to intArrayOf(0x34, 0xC7, 0x59), 0.5f to intArrayOf(0xFF, 0xC1, 0x07), 1f to intArrayOf(0xFF, 0x3B, 0x30))
    val x = f.coerceIn(0f, 1f)
    val (a, b) = if (x <= 0.5f) stops[0] to stops[1] else stops[1] to stops[2]
    val t = (x - a.first) / (b.first - a.first)
    val rgb = IntArray(3) { (a.second[it] + (b.second[it] - a.second[it]) * t).toInt() }
    return "#%02x%02x%02x".format(rgb[0], rgb[1], rgb[2])
}

private fun render(h: MapHolder, pts: List<TrackPoint>, follow: Boolean) {
    val map = h.map ?: return
    val style = map.style ?: return
    if (pts.isEmpty()) return
    val speeds = pts.map { it.speed }.sorted()
    val lo = speeds[(speeds.size * 0.1).toInt().coerceAtMost(speeds.size - 1)]
    val hi = speeds[(speeds.size * 0.9).toInt().coerceAtMost(speeds.size - 1)].coerceAtLeast(lo + 0.5f)
    val features = ArrayList<Feature>(pts.size)
    for (i in 1 until pts.size) {
        val a = pts[i - 1]; val b = pts[i]
        if (a.segment != b.segment) continue
        val f = Feature.fromGeometry(LineString.fromLngLats(listOf(Point.fromLngLat(a.lon, a.lat), Point.fromLngLat(b.lon, b.lat))))
        f.addStringProperty("c", speedColor(((a.speed + b.speed) / 2 - lo) / (hi - lo)))
        features += f
    }
    style.getSourceAs<GeoJsonSource>("track")?.setGeoJson(FeatureCollection.fromFeatures(features))
    val first = pts.first(); val lastP = pts.last()
    val ends = mutableListOf(Feature.fromGeometry(Point.fromLngLat(lastP.lon, lastP.lat)).apply { addStringProperty("c", if (follow) "#1A73E8" else "#FF3B30") })
    if (!follow) ends += Feature.fromGeometry(Point.fromLngLat(first.lon, first.lat)).apply { addStringProperty("c", "#34C759") }
    style.getSourceAs<GeoJsonSource>("ends")?.setGeoJson(FeatureCollection.fromFeatures(ends))

    if (follow) {
        map.easeCamera(CameraUpdateFactory.newLatLngZoom(LatLng(lastP.lat, lastP.lon), if (h.fitted) map.cameraPosition.zoom else 16.0), 600)
        h.fitted = true
    } else if (!h.fitted) {
        h.fitted = true
        if (pts.size == 1) map.moveCamera(CameraUpdateFactory.newLatLngZoom(LatLng(first.lat, first.lon), 16.0))
        else map.moveCamera(CameraUpdateFactory.newLatLngBounds(
            LatLngBounds.Builder().includes(pts.map { LatLng(it.lat, it.lon) }).build(), 60))
    }
}
