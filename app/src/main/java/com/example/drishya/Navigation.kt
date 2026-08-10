package com.example.drishya

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.ui.NavDisplay
import com.example.drishya.data.firebase.FirebaseManager
import com.example.drishya.ui.auth.AuthScreen
import com.example.drishya.ui.main.MainScreen
import com.example.drishya.vision.VisionManager

@Composable
fun MainNavigation(
    visionManager: VisionManager,
    firebaseManager: FirebaseManager,
    onSimulateLocation: (Double, Double) -> Unit,
    onToggleSimulationMode: (Boolean) -> Unit,
    onSpeak: (String) -> Unit = {},
    onMapInstalled: () -> Unit = {}
) {
  // Determine starting screen based on whether the user is already logged in
  val startDestination = if (firebaseManager.isLoggedIn) Main else Auth
  val backStack = rememberNavBackStack(startDestination)

  NavDisplay(
    backStack = backStack,
    onBack = { backStack.removeLastOrNull() },
    entryProvider =
      entryProvider {
        entry<Auth> {
          AuthScreen(
            firebaseManager = firebaseManager,
            onAuthSuccess = {
              // Navigate to Main and clear the backstack to prevent going back to login screen
              backStack.removeLastOrNull()
              backStack.add(Main)
            },
            modifier = Modifier.fillMaxSize()
          )
        }
        entry<Main> {
          MainScreen(
            visionManager = visionManager,
            firebaseManager = firebaseManager,
            onSimulateLocation = onSimulateLocation,
            onToggleSimulationMode = onToggleSimulationMode,
            onSpeak = onSpeak,
            onMapInstalled = onMapInstalled,
            onItemClick = { navKey -> backStack.add(navKey) },
            onSignOut = {
              // Sign out, clear stack, and redirect to Auth Screen
              firebaseManager.signOut()
              backStack.removeLastOrNull()
              backStack.add(Auth)
            },
            modifier = Modifier.fillMaxSize()
          )
        }
      },
  )
}
