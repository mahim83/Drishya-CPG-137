package com.example.drishya.navigation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Turning a routing service's response into the route Drishya guides by.
 *
 * Google's own instruction text is written for people who can see street signs ("Head north
 * on Janpath toward Tolstoy Marg"), so it is taken apart into the pieces guidance actually
 * needs — the kind of turn, the street, a landmark, which side the destination is on — and
 * re-phrased later relative to the walker.
 */
class RouteParsersTest {

    private val googleJson = """
    {
      "routes": [{
        "distanceMeters": 412,
        "duration": "330s",
        "polyline": { "encodedPolyline": "_p~iF~ps|U_ulLnnqC_mqNvxq`@" },
        "legs": [{
          "steps": [
            {
              "distanceMeters": 120,
              "startLocation": { "latLng": { "latitude": 28.6001, "longitude": 77.2001 } },
              "navigationInstruction": { "maneuver": "DEPART",
                "instructions": "Head north on Janpath toward Tolstoy Marg" }
            },
            {
              "distanceMeters": 200,
              "startLocation": { "latLng": { "latitude": 28.6012, "longitude": 77.2001 } },
              "navigationInstruction": { "maneuver": "TURN_LEFT",
                "instructions": "Turn left onto Tolstoy Marg\nPass by State Bank of India (on the left)" }
            },
            {
              "distanceMeters": 5,
              "startLocation": { "latLng": { "latitude": 28.6013 } },
              "navigationInstruction": { "maneuver": "TURN_RIGHT", "instructions": "Turn right" }
            },
            {
              "distanceMeters": 92,
              "startLocation": { "latLng": { "latitude": 28.6012, "longitude": 77.1981 } },
              "navigationInstruction": { "maneuver": "TURN_SLIGHT_RIGHT",
                "instructions": "Slight right toward Barakhamba Road\nDestination will be on the left" }
            }
          ]
        }]
      }]
    }
    """.trimIndent()

    private val destination = Geo.LatLng(28.6010, 77.1975)

    @Test
    fun `google maneuvers keep their turn type and street, not their compass words`() {
        val route = GoogleRouteParser.parse(googleJson, destination)!!
        val depart = route.maneuvers[0]
        assertEquals(ManeuverType.DEPART, depart.type)
        assertEquals("Janpath", depart.street)

        val left = route.maneuvers[1]
        assertEquals(ManeuverType.LEFT, left.type)
        assertEquals("Tolstoy Marg", left.street)
    }

    @Test
    fun `a pass-by note becomes a landmark with its side`() {
        val left = GoogleRouteParser.parse(googleJson, destination)!!.maneuvers[1]
        assertEquals("State Bank of India", left.landmark)
        assertEquals(Side.LEFT, left.landmarkSide)
    }

    @Test
    fun `a step with no usable location is dropped and the rest survive`() {
        val route = GoogleRouteParser.parse(googleJson, destination)!!
        assertEquals(3, route.maneuvers.size)
        assertEquals(ManeuverType.SLIGHT_RIGHT, route.maneuvers[2].type)
        assertEquals("Barakhamba Road", route.maneuvers[2].street)
    }

    @Test
    fun `the destination side is read from the final note`() {
        val route = GoogleRouteParser.parse(googleJson, destination)!!
        assertEquals(Side.LEFT, route.destinationSide)
    }

    @Test
    fun `whole-route distance, duration and path come through`() {
        val route = GoogleRouteParser.parse(googleJson, destination)!!
        assertEquals(412.0, route.totalDistanceM, 0.01)
        assertEquals(330, route.durationSeconds)
        assertEquals(3, route.path.size)
        assertEquals(38.5, route.path[0].lat, 1e-5)
        assertEquals(-120.2, route.path[0].lng, 1e-5)
    }

    @Test
    fun `no routes means no route, not a crash`() {
        assertNull(GoogleRouteParser.parse("""{"routes": []}""", destination))
        assertNull(GoogleRouteParser.parse("not json", destination))
    }

    @Test
    fun `google maneuver names map to the turns a walker makes`() {
        val cases = mapOf(
            "TURN_SHARP_LEFT" to ManeuverType.SHARP_LEFT,
            "TURN_SLIGHT_LEFT" to ManeuverType.SLIGHT_LEFT,
            "UTURN_RIGHT" to ManeuverType.UTURN,
            "FORK_LEFT" to ManeuverType.KEEP_LEFT,
            "RAMP_RIGHT" to ManeuverType.KEEP_RIGHT,
            "ROUNDABOUT_LEFT" to ManeuverType.ROUNDABOUT,
            "STRAIGHT" to ManeuverType.STRAIGHT,
            "NAME_CHANGE" to ManeuverType.STRAIGHT,
            "" to ManeuverType.OTHER,
            "SOMETHING_NEW" to ManeuverType.OTHER
        )
        for ((google, expected) in cases) {
            assertEquals(google, expected, ManeuverType.fromGoogle(google))
        }
    }

    @Test
    fun `osrm steps become the same maneuvers, with a path`() {
        val osrm = """
        {
          "code": "Ok",
          "routes": [{
            "distance": 300.5, "duration": 240.0,
            "geometry": "_p~iF~ps|U_ulLnnqC_mqNvxq`@",
            "legs": [{ "steps": [
              { "name": "Janpath", "distance": 120,
                "maneuver": { "type": "depart", "modifier": "", "location": [77.2001, 28.6001] } },
              { "name": "Tolstoy Marg", "distance": 180,
                "maneuver": { "type": "turn", "modifier": "sharp right", "location": [77.2001, 28.6012] } },
              { "name": "", "distance": 0,
                "maneuver": { "type": "arrive", "modifier": "left", "location": [77.1981, 28.6012] } }
            ]}]
          }]
        }
        """.trimIndent()
        val route = OsrmRouteParser.parse(osrm, destination)
        assertNotNull(route)
        route!!
        assertEquals(ManeuverType.DEPART, route.maneuvers[0].type)
        assertEquals(ManeuverType.SHARP_RIGHT, route.maneuvers[1].type)
        assertEquals("Tolstoy Marg", route.maneuvers[1].street)
        assertEquals(28.6012, route.maneuvers[1].at.lat, 1e-6)
        assertEquals(77.2001, route.maneuvers[1].at.lng, 1e-6)
        assertEquals(Side.LEFT, route.destinationSide)
        assertEquals(3, route.path.size)
        assertEquals(240, route.durationSeconds)
    }
}
