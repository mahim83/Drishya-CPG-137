package com.example.drishya.navigation

/**
 * Shared JVM-test fixture mirroring the production assets/indoor_map.json layout:
 * a single central corridor along +Y with rooms branching off at hidden junctions.
 */
const val TEST_MAP_JSON = """
{
  "nodes": [
    { "id": "LOBBY", "displayName": "Lobby", "x": 0.0, "y": 0.0 },
    { "id": "GARDEN", "displayName": "Garden", "x": 0.0, "y": -6.0 },
    { "id": "JUNCTION_Y3", "displayName": "Hallway Junction", "x": 0.0, "y": 3.0, "hidden": true },
    { "id": "DRAWING_ROOM", "displayName": "Drawing Room", "x": 4.0, "y": 3.0, "aliases": ["DRAWING"] },
    { "id": "JUNCTION_Y5", "displayName": "Hallway Junction", "x": 0.0, "y": 5.0, "hidden": true },
    { "id": "WASHROOM", "displayName": "Washroom", "x": -3.0, "y": 5.0, "aliases": ["TOILET", "BATHROOM", "RESTROOM"] },
    { "id": "JUNCTION_Y8", "displayName": "Hallway Junction", "x": 0.0, "y": 8.0, "hidden": true },
    { "id": "SLEEPING_ROOM", "displayName": "Sleeping Room", "x": 4.0, "y": 8.0, "aliases": ["BEDROOM"] },
    { "id": "JUNCTION_Y10", "displayName": "Hallway Junction", "x": 0.0, "y": 10.0, "hidden": true },
    { "id": "STAIRS", "displayName": "Stairs", "x": -4.0, "y": 10.0 }
  ],
  "edges": [
    ["LOBBY", "GARDEN"],
    ["LOBBY", "JUNCTION_Y3"],
    ["JUNCTION_Y3", "DRAWING_ROOM"],
    ["JUNCTION_Y3", "JUNCTION_Y5"],
    ["JUNCTION_Y5", "WASHROOM"],
    ["JUNCTION_Y5", "JUNCTION_Y8"],
    ["JUNCTION_Y8", "SLEEPING_ROOM"],
    ["JUNCTION_Y8", "JUNCTION_Y10"],
    ["JUNCTION_Y10", "STAIRS"]
  ]
}
"""
