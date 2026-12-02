package com.openai.alarmcompanion.core.context

import kotlin.math.*

data class GeoPoint(val latitude: Double, val longitude: Double)
data class PlaceShape(val center: GeoPoint, val radiusMeters: Double, val outerMarginMeters: Double, val nearby: Boolean, val polygon: List<GeoPoint> = emptyList())
data class PlaceAssessment(val side: PlaceSide, val distanceBeyondOuterMeters: Double)

/** Uncertainty-disc classification. Polygon edges are measured in a local metric projection. */
object PlaceGeometry {
    fun assess(shape: PlaceShape, fix: GeoPoint, accuracyMeters: Double): PlaceAssessment {
        val cap = if (shape.nearby) 25.0 else 100.0
        if (!accuracyMeters.isFinite() || accuracyMeters <= 0 || accuracyMeters > cap) return PlaceAssessment(PlaceSide.UNKNOWN,0.0)
        val centerDistance = distance(shape.center,fix)
        if (shape.polygon.isEmpty()) {
            val beyond = centerDistance - (shape.radiusMeters + shape.outerMarginMeters)
            return PlaceAssessment(when {
                centerDistance + accuracyMeters < shape.radiusMeters -> PlaceSide.INSIDE
                centerDistance - accuracyMeters > shape.radiusMeters + shape.outerMarginMeters -> PlaceSide.OUTSIDE
                else -> PlaceSide.UNKNOWN
            },beyond)
        }
        val inside = pointInPolygon(fix,shape.polygon)
        val edge = edgeDistance(fix,shape.polygon)
        return PlaceAssessment(when {
            inside && edge > accuracyMeters -> PlaceSide.INSIDE
            !inside && edge > shape.outerMarginMeters + accuracyMeters -> PlaceSide.OUTSIDE
            else -> PlaceSide.UNKNOWN
        },if(inside)0.0 else edge-shape.outerMarginMeters)
    }
    fun distance(a:GeoPoint,b:GeoPoint):Double {
        val lat1=Math.toRadians(a.latitude);val lat2=Math.toRadians(b.latitude)
        val dLat=lat2-lat1;val dLon=Math.toRadians(b.longitude-a.longitude)
        val h=sin(dLat/2).pow(2)+cos(lat1)*cos(lat2)*sin(dLon/2).pow(2)
        return 12_742_000.0*asin(min(1.0,sqrt(h)))
    }
    private fun pointInPolygon(p:GeoPoint,points:List<GeoPoint>):Boolean {
        var inside=false
        for(i in points.indices){val a=points[i];val b=points[(i+1)%points.size];if((a.latitude>p.latitude)!=(b.latitude>p.latitude)&&p.longitude<(b.longitude-a.longitude)*(p.latitude-a.latitude)/(b.latitude-a.latitude)+a.longitude)inside=!inside}
        return inside
    }
    private fun edgeDistance(p:GeoPoint,points:List<GeoPoint>):Double {
        val cosLat=cos(Math.toRadians(p.latitude));val scale=111_195.0
        var best=Double.POSITIVE_INFINITY
        for(i in points.indices){val a=points[i];val b=points[(i+1)%points.size]
            val ax=(a.longitude-p.longitude)*cosLat*scale;val ay=(a.latitude-p.latitude)*scale
            val bx=(b.longitude-p.longitude)*cosLat*scale;val by=(b.latitude-p.latitude)*scale
            val dx=bx-ax;val dy=by-ay;val t=if(dx*dx+dy*dy==0.0)0.0 else (-ax*dx-ay*dy)/(dx*dx+dy*dy)
            val x=ax+t.coerceIn(0.0,1.0)*dx;val y=ay+t.coerceIn(0.0,1.0)*dy
            best=min(best,hypot(x,y))
        }
        return best
    }
}
