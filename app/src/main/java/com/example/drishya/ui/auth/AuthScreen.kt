package com.example.drishya.ui.auth

import android.widget.Toast
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.Image
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.layout.ContentScale
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.drishya.data.firebase.FirebaseManager
import com.example.drishya.BuildConfig
import kotlinx.coroutines.delay
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import com.google.android.gms.auth.api.signin.GoogleSignIn
import com.google.android.gms.auth.api.signin.GoogleSignInOptions
import com.google.android.gms.common.api.ApiException
import android.app.Activity
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AuthScreen(
    firebaseManager: FirebaseManager,
    onAuthSuccess: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val activity = remember(context) {
        var c = context
        while (c is android.content.ContextWrapper) {
            if (c is android.app.Activity) break
            c = c.baseContext
        }
        c as? android.app.Activity
    }

    var selectedTab by remember { mutableStateOf(0) } // 0 = Email/Password, 1 = Phone OTP
    var isSignUp by remember { mutableStateOf(false) }
    
    // Email inputs
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var passwordVisible by remember { mutableStateOf(false) }
    
    // Phone inputs
    var phoneNumber by remember { mutableStateOf("") }
    var otpCode by remember { mutableStateOf("") }
    var isOtpSent by remember { mutableStateOf(false) }
    
    var isLoading by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }

    // Forgot password states
    var showForgotPasswordDialog by remember { mutableStateOf(false) }
    var forgotPasswordEmail by remember { mutableStateOf("") }
    
    // OTP resend states
    var otpResendCountdown by remember { mutableStateOf(0) }

    LaunchedEffect(otpResendCountdown) {
        if (otpResendCountdown > 0) {
            delay(1000L)
            otpResendCountdown--
        }
    }

    var fullName by remember { mutableStateOf("") }
    var regPhoneNumber by remember { mutableStateOf("") }
    var showEmailVerificationDialog by remember { mutableStateOf(false) }
    var verificationOtpCode by remember { mutableStateOf("") }
    var verificationOtpResendCountdown by remember { mutableStateOf(0) }

    LaunchedEffect(verificationOtpResendCountdown) {
        if (verificationOtpResendCountdown > 0) {
            delay(1000L)
            verificationOtpResendCountdown--
        }
    }

    var showCompleteProfileDialog by remember { mutableStateOf(false) }
    var profileCompleteName by remember { mutableStateOf("") }
    var profileCompletePhone by remember { mutableStateOf("") }
    var profileCompletePassword by remember { mutableStateOf("") }
    var profileCompletePasswordVisible by remember { mutableStateOf(false) }
    var profileCompleteOtpCode by remember { mutableStateOf("") }
    var isProfileCompleteOtpSent by remember { mutableStateOf(false) }
    var profileCompleteOtpCountdown by remember { mutableStateOf(0) }

    LaunchedEffect(profileCompleteOtpCountdown) {
        if (profileCompleteOtpCountdown > 0) {
            delay(1000L)
            profileCompleteOtpCountdown--
        }
    }

    var showStandardOtpDialog by remember { mutableStateOf(false) }
    var standardOtpPhone by remember { mutableStateOf("") }
    var standardOtpFlow by remember { mutableStateOf("") }
    var standardOtpResendCountdown by remember { mutableStateOf(0) }
    /** Set when Play Services auto-read the SMS, so the code box can announce itself done. */
    var otpAutoVerified by remember { mutableStateOf(false) }

    // ── One phone-verification path for every flow ──
    // Firebase Phone Auth is the only OTP provider now (Blaze plan). Register, login and
    // complete-profile all call startPhoneVerification, tag themselves with a flow name,
    // and share the same dialog and the same completion handler below.

    /** Runs the account work that follows a proven phone number. */
    fun completeVerifiedPhoneFlow(flow: String, verifiedPhone: String) {
        when (flow) {
            "REGISTER" -> {
                firebaseManager.signUpUser(email, password) { signUpSuccess, signUpMsg ->
                    if (signUpSuccess) {
                        firebaseManager.saveUserProfile(fullName, verifiedPhone) { _, _ ->
                            firebaseManager.sendEmailVerification { _, _ ->
                                isLoading = false
                                showStandardOtpDialog = false
                                showEmailVerificationDialog = true
                                Toast.makeText(context, "Registration successful! Verification email sent.", Toast.LENGTH_SHORT).show()
                            }
                        }
                    } else {
                        isLoading = false
                        showStandardOtpDialog = false
                        errorMessage = signUpMsg
                    }
                }
            }
            "LOGIN" -> {
                firebaseManager.loginWithVerifiedPhone(verifiedPhone) { loginSuccess, loginMsg ->
                    isLoading = false
                    showStandardOtpDialog = false
                    if (loginSuccess) {
                        Toast.makeText(context, "Sign in successful!", Toast.LENGTH_SHORT).show()
                        onAuthSuccess()
                    } else {
                        errorMessage = loginMsg
                    }
                }
            }
            "COMPLETE_PROFILE" -> {
                firebaseManager.linkEmailPassword(profileCompletePassword) { linkSuccess, linkMsg ->
                    if (linkSuccess) {
                        firebaseManager.saveUserProfile(profileCompleteName, verifiedPhone) { saveSuccess, saveMsg ->
                            isLoading = false
                            showStandardOtpDialog = false
                            if (saveSuccess) {
                                Toast.makeText(context, "Profile completed successfully!", Toast.LENGTH_SHORT).show()
                                showCompleteProfileDialog = false
                                onAuthSuccess()
                            } else {
                                Toast.makeText(context, "Failed to save profile: $saveMsg", Toast.LENGTH_LONG).show()
                            }
                        }
                    } else {
                        isLoading = false
                        showStandardOtpDialog = false
                        Toast.makeText(context, "Failed to link password: $linkMsg", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    /** Sends the OTP and opens the verification dialog. [onError] reports send failures. */
    fun startPhoneVerification(rawPhone: String, flow: String, onError: (String) -> Unit) {
        val act = activity
        if (act == null) {
            onError("Could not start verification: no active window.")
            return
        }
        val normalized = firebaseManager.normalizePhoneNumber(rawPhone)
        isLoading = true
        otpAutoVerified = false
        standardOtpPhone = normalized
        standardOtpFlow = flow
        firebaseManager.sendOtpCode(
            phoneNumber = normalized,
            activity = act,
            onAutoVerified = {
                // Play Services read the SMS itself — skip the code box entirely.
                otpAutoVerified = true
                isLoading = true
                completeVerifiedPhoneFlow(flow, normalized)
            }
        ) { success, msg ->
            if (otpAutoVerified) return@sendOtpCode // auto path already took over
            isLoading = false
            if (success) {
                standardOtpResendCountdown = 60
                showStandardOtpDialog = true
            } else {
                onError(msg)
            }
        }
    }

    LaunchedEffect(standardOtpResendCountdown) {
        if (standardOtpResendCountdown > 0) {
            delay(1000L)
            standardOtpResendCountdown--
        }
    }

    val googleSignInLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            try {
                val task = GoogleSignIn.getSignedInAccountFromIntent(result.data)
                val account = task.getResult(ApiException::class.java)
                val idToken = account?.idToken
                if (idToken != null) {
                    isLoading = true
                    firebaseManager.signInWithGoogleToken(idToken) { success, msg ->
                        if (success) {
                            firebaseManager.fetchUserProfile { exists ->
                                isLoading = false
                                val missingPhone = firebaseManager.currentUserPhone.isNullOrBlank()
                                if (!exists || missingPhone) {
                                    profileCompleteName = firebaseManager.firebaseAuth?.currentUser?.displayName ?: ""
                                    profileCompletePhone = ""
                                    profileCompletePassword = ""
                                    isProfileCompleteOtpSent = false
                                    profileCompleteOtpCode = ""
                                    showCompleteProfileDialog = true
                                } else {
                                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                                    onAuthSuccess()
                                }
                            }
                        } else {
                            isLoading = false
                            errorMessage = msg
                        }
                    }
                } else {
                    isLoading = false
                    errorMessage = "Google Sign-In: Could not retrieve ID Token."
                }
            } catch (e: Exception) {
                isLoading = false
                errorMessage = "Google Sign-In failed: ${e.localizedMessage ?: "Unknown Error"}"
            }
        } else {
            isLoading = false
            errorMessage = "Google Sign-In was cancelled or failed."
        }
    }

    // Pulsing background orb animation
    val infiniteTransition = rememberInfiniteTransition(label = "background")
    val pulseScale by infiniteTransition.animateFloat(
        initialValue = 0.8f,
        targetValue = 1.2f,
        animationSpec = infiniteRepeatable(
            animation = tween(4000, easing = EaseInOutSine),
            repeatMode = RepeatMode.Reverse
        ),
        label = "scale"
    )

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color(0xFFF8FAFC))
    ) {
        // Glowing Neon Background Orbs suited for light mode
        Box(
            modifier = Modifier
                .size(280.dp)
                .align(Alignment.TopEnd)
                .offset(x = 60.dp, y = (-60).dp)
                .blur(80.dp)
                .clip(CircleShape)
                .background(Color(0xFF818CF8).copy(alpha = 0.22f * pulseScale))
        )
        
        Box(
            modifier = Modifier
                .size(300.dp)
                .align(Alignment.BottomStart)
                .offset(x = (-60).dp, y = 60.dp)
                .blur(90.dp)
                .clip(CircleShape)
                .background(Color(0xFF22D3EE).copy(alpha = 0.18f * pulseScale))
        )

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(16.dp)
                .verticalScroll(rememberScrollState())
                .safeDrawingPadding(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            // Premium Chrome Branding Logo
            Image(
                painter = painterResource(id = com.example.drishya.R.drawable.drishya_logo),
                contentDescription = "Drishya Logo",
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxWidth(if (isSignUp) 0.6f else 0.8f)
                    .aspectRatio(1.9f)
                    .clip(RoundedCornerShape(16.dp))
                    .border(1.dp, Color(0xFF4F46E5).copy(alpha = 0.15f), RoundedCornerShape(16.dp))
            )
            Spacer(modifier = Modifier.height(if (isSignUp) 4.dp else 8.dp))

            // Glassmorphic Auth Form Card (Light Theme)
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .animateContentSize(),
                shape = RoundedCornerShape(20.dp),
                colors = CardDefaults.cardColors(containerColor = Color(0xCCFFFFFF)),
                border = BorderStroke(1.dp, Color(0x1F000000))
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    // Custom Tab Row for Email vs Phone OTP
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 8.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color(0x0F000000))
                            .padding(3.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(7.dp))
                                .background(if (selectedTab == 0) Color(0xFF4F46E5) else Color.Transparent)
                                .clickable { 
                                    selectedTab = 0 
                                    errorMessage = null
                                }
                                .padding(vertical = 6.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "Email / Password", 
                                color = if (selectedTab == 0) Color.White else Color(0xFF475569), 
                                fontWeight = FontWeight.Bold, 
                                fontSize = 12.sp
                            )
                        }
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(7.dp))
                                .background(if (selectedTab == 1) Color(0xFF4F46E5) else Color.Transparent)
                                .clickable { 
                                    selectedTab = 1 
                                    errorMessage = null
                                }
                                .padding(vertical = 6.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "Phone OTP", 
                                color = if (selectedTab == 1) Color.White else Color(0xFF475569), 
                                fontWeight = FontWeight.Bold, 
                                fontSize = 12.sp
                            )
                        }
                    }

                    Text(
                        text = if (selectedTab == 0) {
                            if (isSignUp) "Create Account" else "Welcome Back"
                        } else {
                            if (isOtpSent) "Verify OTP Code" else "Secure Phone Login"
                        },
                        style = MaterialTheme.typography.titleMedium,
                        color = Color(0xFF0F172A),
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.align(Alignment.Start)
                    )
                    
                    Text(
                        text = if (selectedTab == 0) {
                            if (isSignUp) "Register to save custom targets & settings" else "Sign in to access your logs & maps profile"
                        } else {
                            if (isOtpSent) "Enter the 6-digit code sent to your mobile" else "Verify your mobile to navigate instantly"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFF64748B),
                        modifier = Modifier
                            .align(Alignment.Start)
                            .padding(top = 1.dp, bottom = 8.dp)
                    )

                    // Error Message Banner (Light Red)
                    AnimatedVisibility(
                        visible = errorMessage != null,
                        enter = fadeIn() + expandVertically(),
                        exit = fadeOut() + shrinkVertically()
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(bottom = 10.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(Color(0xFFFEE2E2))
                                .border(1.dp, Color(0xFFFCA5A5), RoundedCornerShape(8.dp))
                                .padding(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Default.Warning,
                                contentDescription = "Error",
                                tint = Color(0xFFB91C1C),
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = errorMessage ?: "",
                                color = Color(0xFFB91C1C),
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium
                            )
                        }
                    }

                    if (selectedTab == 0) {
                        if (isSignUp) {
                            // Full Name Field
                            OutlinedTextField(
                                value = fullName,
                                onValueChange = {
                                    fullName = it
                                    errorMessage = null
                                },
                                label = { Text("Full Name", color = Color(0xFF64748B)) },
                                colors = OutlinedTextFieldDefaults.colors(
                                    focusedTextColor = Color(0xFF0F172A),
                                    unfocusedTextColor = Color(0xFF0F172A),
                                    focusedBorderColor = Color(0xFF4F46E5),
                                    unfocusedBorderColor = Color(0xFFCBD5E1),
                                    cursorColor = Color(0xFF4F46E5)
                                ),
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            
                            Spacer(modifier = Modifier.height(4.dp))

                            // Phone Number Field
                            OutlinedTextField(
                                value = regPhoneNumber,
                                onValueChange = {
                                    regPhoneNumber = it
                                    errorMessage = null
                                },
                                label = { Text("Phone Number (+ prefix)", color = Color(0xFF64748B)) },
                                colors = OutlinedTextFieldDefaults.colors(
                                    focusedTextColor = Color(0xFF0F172A),
                                    unfocusedTextColor = Color(0xFF0F172A),
                                    focusedBorderColor = Color(0xFF4F46E5),
                                    unfocusedBorderColor = Color(0xFFCBD5E1),
                                    cursorColor = Color(0xFF4F46E5)
                                ),
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                                modifier = Modifier.fillMaxWidth()
                            )

                            Spacer(modifier = Modifier.height(4.dp))
                        }

                        // Email Field
                        OutlinedTextField(
                            value = email,
                            onValueChange = {
                                email = it
                                errorMessage = null
                            },
                            label = { Text("Email Address", color = Color(0xFF64748B)) },
                            colors = OutlinedTextFieldDefaults.colors(
                                    focusedTextColor = Color(0xFF0F172A),
                                    unfocusedTextColor = Color(0xFF0F172A),
                                    focusedBorderColor = Color(0xFF4F46E5),
                                    unfocusedBorderColor = Color(0xFFCBD5E1),
                                    cursorColor = Color(0xFF4F46E5)
                                ),
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                            modifier = Modifier.fillMaxWidth()
                        )

                        Spacer(modifier = Modifier.height(4.dp))

                        // Password Field
                        OutlinedTextField(
                            value = password,
                            onValueChange = {
                                password = it
                                errorMessage = null
                            },
                            label = { Text("Password", color = Color(0xFF64748B)) },
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedTextColor = Color(0xFF0F172A),
                                unfocusedTextColor = Color(0xFF0F172A),
                                focusedBorderColor = Color(0xFF4F46E5),
                                unfocusedBorderColor = Color(0xFFCBD5E1),
                                cursorColor = Color(0xFF4F46E5)
                            ),
                            singleLine = true,
                            visualTransformation = if (passwordVisible) VisualTransformation.None else PasswordVisualTransformation(),
                            trailingIcon = {
                                Text(
                                    text = if (passwordVisible) "HIDE" else "SHOW",
                                    color = Color(0xFF4F46E5),
                                    modifier = Modifier
                                        .padding(end = 12.dp)
                                        .clickable { passwordVisible = !passwordVisible },
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 11.sp
                                )
                            },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            modifier = Modifier.fillMaxWidth()
                        )

                        if (!isSignUp) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 4.dp),
                                horizontalArrangement = Arrangement.End
                            ) {
                                Text(
                                    text = "Forgot Password?",
                                    color = Color(0xFF4F46E5),
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.clickable {
                                        forgotPasswordEmail = email
                                        showForgotPasswordDialog = true
                                    }
                                )
                            }
                            Spacer(modifier = Modifier.height(6.dp))
                        } else {
                            Spacer(modifier = Modifier.height(8.dp))
                        }

                        // Submit Button
                        Button(
                            onClick = {
                                if (email.isBlank() || password.isBlank()) {
                                    errorMessage = "Fields cannot be empty."
                                    return@Button
                                }
                                if (!email.contains("@")) {
                                    errorMessage = "Please enter a valid email address."
                                    return@Button
                                }
                                if (password.length < 6) {
                                    errorMessage = "Password must be at least 6 characters."
                                    return@Button
                                }
                                if (isSignUp) {
                                    if (fullName.isBlank()) {
                                        errorMessage = "Please enter your name."
                                        return@Button
                                    }
                                    if (regPhoneNumber.isBlank()) {
                                        errorMessage = "Please enter your phone number."
                                        return@Button
                                    }
                                }

                                isLoading = true
                                errorMessage = null
                                
                                if (isSignUp) {
                                    firebaseManager.checkEmailExists(email) { emailExists ->
                                        if (emailExists) {
                                            isLoading = false
                                            errorMessage = "This email address is already registered."
                                        } else {
                                            firebaseManager.checkPhoneExists(regPhoneNumber) { phoneExists ->
                                                if (phoneExists) {
                                                    isLoading = false
                                                    errorMessage = "This phone number is already registered."
                                                } else {
                                                    isLoading = false
                                                    startPhoneVerification(regPhoneNumber, "REGISTER") {
                                                        errorMessage = it
                                                    }
                                                }
                                            }
                                        }
                                    }
                                } else {
                                    // Login flow
                                    firebaseManager.checkEmailExists(email) { emailExists ->
                                        if (!emailExists) {
                                            isLoading = false
                                            errorMessage = "This email is not registered. Please register first."
                                        } else {
                                            firebaseManager.loginUser(email, password) { success, msg ->
                                                isLoading = false
                                                if (success) {
                                                    if (firebaseManager.isFirebaseLive && !firebaseManager.isEmailVerified) {
                                                        showEmailVerificationDialog = true
                                                    } else {
                                                        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                                                        onAuthSuccess()
                                                    }
                                                } else {
                                                    errorMessage = msg
                                                }
                                            }
                                        }
                                    }
                                }
                            },
                            enabled = !isLoading,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color(0xFF4F46E5),
                                disabledContainerColor = Color(0xFF4F46E5).copy(alpha = 0.5f)
                            ),
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(44.dp)
                        ) {
                            if (isLoading) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(20.dp),
                                    color = Color.White,
                                    strokeWidth = 2.dp
                                )
                            } else {
                                Text(
                                    text = if (isSignUp) "CREATE ACCOUNT" else "SIGN IN",
                                    color = Color.White,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 13.sp,
                                    letterSpacing = 1.sp
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(6.dp))

                        // Toggle Auth mode
                        Row(
                            modifier = Modifier.clickable {
                                isSignUp = !isSignUp
                                errorMessage = null
                                password = ""
                            },
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = if (isSignUp) "Already have an account? " else "Don't have an account? ",
                                color = Color(0xFF64748B),
                                fontSize = 12.sp
                            )
                            Text(
                                text = if (isSignUp) "Sign In" else "Register",
                                color = Color(0xFF4F46E5),
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    } else {
                        // Phone Auth Tab
                        OutlinedTextField(
                            value = phoneNumber,
                            onValueChange = {
                                phoneNumber = it
                                errorMessage = null
                            },
                            label = { Text("Phone Number (with + prefix)", color = Color(0xFF64748B)) },
                            placeholder = { Text("+91 98765 43210", color = Color(0xFF94A3B8)) },
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedTextColor = Color(0xFF0F172A),
                                unfocusedTextColor = Color(0xFF0F172A),
                                focusedBorderColor = Color(0xFF4F46E5),
                                unfocusedBorderColor = Color(0xFFCBD5E1),
                                cursorColor = Color(0xFF4F46E5)
                            ),
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                            modifier = Modifier.fillMaxWidth()
                        )

                        Spacer(modifier = Modifier.height(8.dp))

                        Button(
                            onClick = {
                                if (phoneNumber.isBlank() || phoneNumber.length < 8) {
                                    errorMessage = "Please enter a valid phone number (e.g. +91XXXXXXXXXX)."
                                    return@Button
                                }

                                isLoading = true
                                errorMessage = null

                                firebaseManager.checkPhoneExists(phoneNumber) { exists ->
                                    if (exists) {
                                        isLoading = false
                                        startPhoneVerification(phoneNumber, "LOGIN") { errorMessage = it }
                                    } else {
                                        isLoading = false
                                        errorMessage = "This phone number is not registered. Please register first."
                                    }
                                }
                            },
                            enabled = !isLoading,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color(0xFF4F46E5),
                                disabledContainerColor = Color(0xFF4F46E5).copy(alpha = 0.5f)
                            ),
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(44.dp)
                        ) {
                            if (isLoading) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(20.dp),
                                    color = Color.White,
                                    strokeWidth = 2.dp
                                )
                            } else {
                                Text(
                                    text = "VERIFY PHONE & SIGN IN",
                                    color = Color.White,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 13.sp,
                                    letterSpacing = 0.5.sp
                                )
                            }
                        }
                    }

                    // Divider segment
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        HorizontalDivider(modifier = Modifier.weight(1f), color = Color(0x1F000000))
                        Text(
                            text = "OR CONTINUE WITH", 
                            color = Color(0xFF94A3B8), 
                            fontSize = 10.sp, 
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.padding(horizontal = 12.dp)
                        )
                        HorizontalDivider(modifier = Modifier.weight(1f), color = Color(0x1AFFFFFF))
                    }
                    Spacer(modifier = Modifier.height(6.dp))

                    // Premium Google Sign-In Button
                    OutlinedButton(
                        onClick = {
                            errorMessage = null
                            if (!firebaseManager.isFirebaseLive) {
                                isLoading = true
                                firebaseManager.signInWithGoogleToken("mock_google_id_token") { success, msg ->
                                    isLoading = false
                                    if (success) {
                                        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                                        onAuthSuccess()
                                    } else {
                                        errorMessage = msg
                                    }
                                }
                            } else {
                                try {
                                    isLoading = true
                                    val gso = GoogleSignInOptions.Builder(GoogleSignInOptions.DEFAULT_SIGN_IN)
                                        .requestIdToken("103944071738-qnfb0cgc1rvu5kdt06vvgf2fnkhjs5db.apps.googleusercontent.com")
                                        .requestEmail()
                                        .build()
                                    val googleSignInClient = GoogleSignIn.getClient(context, gso)
                                    googleSignInClient.signOut().addOnCompleteListener {
                                        val signInIntent = googleSignInClient.signInIntent
                                        googleSignInLauncher.launch(signInIntent)
                                    }
                                } catch (e: Exception) {
                                    isLoading = false
                                    errorMessage = "Google Sign-In initialization failed: ${e.localizedMessage}"
                                }
                            }
                        },
                        enabled = !isLoading,
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, Color(0xFFCBD5E1)),
                        colors = ButtonDefaults.outlinedButtonColors(
                            containerColor = Color.White,
                            contentColor = Color(0xFF0F172A)
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(44.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.Center
                        ) {
                            // High contrast simulated Google color palette icons
                            Row(modifier = Modifier.padding(end = 12.dp)) {
                                Box(modifier = Modifier.size(6.dp).clip(CircleShape).background(Color(0xFFEA4335)))
                                Spacer(modifier = Modifier.width(3.dp))
                                Box(modifier = Modifier.size(6.dp).clip(CircleShape).background(Color(0xFF34A853)))
                                Spacer(modifier = Modifier.width(3.dp))
                                Box(modifier = Modifier.size(6.dp).clip(CircleShape).background(Color(0xFFFBBC05)))
                                Spacer(modifier = Modifier.width(3.dp))
                                Box(modifier = Modifier.size(6.dp).clip(CircleShape).background(Color(0xFF4285F4)))
                            }
                            Text(
                                text = "Sign in with Google",
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Bold,
                                color = Color(0xFF0F172A),
                                letterSpacing = 0.5.sp
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            // Continue as Guest Bypass
            TextButton(
                onClick = {
                    firebaseManager.continueAsGuest()
                    onAuthSuccess()
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(44.dp)
                    .border(1.dp, Color(0xFFCBD5E1), RoundedCornerShape(10.dp))
            ) {
                Text(
                    text = "CONTINUE AS GUEST",
                    color = Color(0xFF4F46E5),
                    fontWeight = FontWeight.Bold,
                    fontSize = 13.sp,
                    letterSpacing = 1.sp
                )
            }

            Spacer(modifier = Modifier.height(8.dp))

            // Footer displaying Firebase mode
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
                modifier = Modifier
                    .clip(RoundedCornerShape(20.dp))
                    .background(Color(0x0F000000))
                    .padding(horizontal = 14.dp, vertical = 6.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(if (firebaseManager.isFirebaseLive) Color(0xFF10B981) else Color(0xFFF59E0B))
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = if (firebaseManager.isFirebaseLive) "Firebase Cloud Sync: Active" else "Offline Simulation Mode",
                    color = Color(0xFF64748B),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium
                )
            }
        }

        if (showForgotPasswordDialog) {
            AlertDialog(
                onDismissRequest = { showForgotPasswordDialog = false },
                title = {
                    Text(
                        text = "Reset Password",
                        fontWeight = FontWeight.Bold,
                        color = Color(0xFF0F172A),
                        fontSize = 18.sp
                    )
                },
                text = {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState())
                    ) {
                        Text(
                            text = "Enter your email address and we'll send you a recovery link to reset your password.",
                            color = Color(0xFF64748B),
                            fontSize = 13.sp,
                            modifier = Modifier.padding(bottom = 16.dp)
                        )
                        OutlinedTextField(
                            value = forgotPasswordEmail,
                            onValueChange = { forgotPasswordEmail = it },
                            label = { Text("Email Address", color = Color(0xFF64748B)) },
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedTextColor = Color(0xFF0F172A),
                                unfocusedTextColor = Color(0xFF0F172A),
                                focusedBorderColor = Color(0xFF4F46E5),
                                unfocusedBorderColor = Color(0xFFCBD5E1),
                                cursorColor = Color(0xFF4F46E5)
                            ),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        
                        Spacer(modifier = Modifier.height(16.dp))
                        
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(Color(0xFFFFF7ED), RoundedCornerShape(8.dp))
                                .padding(12.dp),
                            verticalAlignment = Alignment.Top
                        ) {
                            Icon(
                                imageVector = Icons.Default.Warning,
                                contentDescription = "Spam Warning",
                                tint = Color(0xFFEA580C),
                                modifier = Modifier.size(20.dp).padding(top = 2.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "Note: The recovery email may take a minute or two to arrive. Please also check your spam or junk folder.",
                                color = Color(0xFF9A3412),
                                fontSize = 12.sp,
                                lineHeight = 16.sp
                            )
                        }
                    }
                },
                confirmButton = {
                    Button(
                        onClick = {
                            if (forgotPasswordEmail.isBlank() || !forgotPasswordEmail.contains("@")) {
                                Toast.makeText(context, "Please enter a valid email address.", Toast.LENGTH_SHORT).show()
                                return@Button
                            }
                            
                            isLoading = true
                            firebaseManager.sendPasswordResetEmail(forgotPasswordEmail) { success, msg ->
                                isLoading = false
                                Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                                if (success) {
                                    showForgotPasswordDialog = false
                                }
                            }
                        },
                        enabled = !isLoading,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color(0xFF4F46E5),
                            disabledContainerColor = Color(0xFF4F46E5).copy(alpha = 0.5f)
                        )
                    ) {
                        if (isLoading) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), color = Color.White, strokeWidth = 2.dp)
                        } else {
                            Text("Send Reset Link", color = Color.White, fontWeight = FontWeight.Bold)
                        }
                    }
                },
                dismissButton = {
                    TextButton(
                        onClick = { showForgotPasswordDialog = false }
                    ) {
                        Text("Cancel", color = Color(0xFF64748B))
                    }
                },
                containerColor = Color.White,
                shape = RoundedCornerShape(16.dp)
            )
        }

        if (showEmailVerificationDialog) {
            AlertDialog(
                onDismissRequest = { showEmailVerificationDialog = false },
                title = {
                    Text(
                        text = "Verify Your Account",
                        fontWeight = FontWeight.Bold,
                        color = Color(0xFF0F172A),
                        fontSize = 18.sp
                    )
                },
                text = {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState())
                            .animateContentSize()
                    ) {
                        Text(
                            text = "We have sent a verification link to $email. Please check your inbox and verify your email.",
                            color = Color(0xFF475569),
                            fontSize = 14.sp,
                            modifier = Modifier.padding(bottom = 12.dp)
                        )
                        
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(Color(0xFFFFF7ED), RoundedCornerShape(8.dp))
                                .padding(12.dp),
                            verticalAlignment = Alignment.Top
                        ) {
                            Icon(
                                imageVector = Icons.Default.Warning,
                                contentDescription = "Spam Warning",
                                tint = Color(0xFFEA580C),
                                modifier = Modifier.size(20.dp).padding(top = 2.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "Can't find the email? It may take a minute or two to arrive. Please also check your spam or junk folder.",
                                color = Color(0xFF9A3412),
                                fontSize = 12.sp,
                                lineHeight = 16.sp
                            )
                        }
                    }
                },
                confirmButton = {
                    Button(
                        onClick = {
                            isLoading = true
                            errorMessage = null
                            
                            firebaseManager.reloadUser { reloadSuccess, reloadMsg ->
                                isLoading = false
                                if (reloadSuccess) {
                                    if (firebaseManager.isEmailVerified) {
                                        Toast.makeText(context, "Verification complete! Welcome to Drishya.", Toast.LENGTH_SHORT).show()
                                        showEmailVerificationDialog = false
                                        onAuthSuccess()
                                    } else {
                                        Toast.makeText(context, "Email is not verified yet. Please check your inbox.", Toast.LENGTH_LONG).show()
                                    }
                                } else {
                                    Toast.makeText(context, "Error checking verification status: $reloadMsg", Toast.LENGTH_LONG).show()
                                }
                            }
                        },
                        enabled = !isLoading,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color(0xFF4F46E5),
                            disabledContainerColor = Color(0xFF4F46E5).copy(alpha = 0.5f)
                        )
                    ) {
                        if (isLoading) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), color = Color.White, strokeWidth = 2.dp)
                        } else {
                            Text("Verify & Continue", color = Color.White, fontWeight = FontWeight.Bold)
                        }
                    }
                },
                dismissButton = {
                    Row {
                        TextButton(
                            onClick = {
                                isLoading = true
                                firebaseManager.sendEmailVerification { success, msg ->
                                    isLoading = false
                                    Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                                }
                            }
                        ) {
                            Text("Resend Email", color = Color(0xFF4F46E5))
                        }
                        Spacer(modifier = Modifier.width(4.dp))
                        TextButton(
                            onClick = { showEmailVerificationDialog = false }
                        ) {
                            Text("Cancel", color = Color(0xFF64748B))
                        }
                    }
                },
                containerColor = Color.White,
                shape = RoundedCornerShape(16.dp)
            )
        }

        if (showCompleteProfileDialog) {
            Dialog(
                onDismissRequest = {
                    firebaseManager.signOut()
                    showCompleteProfileDialog = false
                },
                properties = DialogProperties(usePlatformDefaultWidth = false)
            ) {
                Surface(
                    modifier = Modifier
                        .fillMaxWidth(0.9f)
                        .wrapContentHeight()
                        .padding(16.dp),
                    shape = RoundedCornerShape(16.dp),
                    color = Color.White,
                    tonalElevation = 8.dp
                ) {
                    Column(
                        modifier = Modifier
                            .padding(20.dp)
                            .verticalScroll(rememberScrollState())
                            .animateContentSize()
                    ) {
                        Text(
                            text = "Complete Your Profile",
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFF0F172A),
                            fontSize = 18.sp,
                            modifier = Modifier.padding(bottom = 8.dp)
                        )

                        Text(
                            text = "Please enter your name, phone number, and a password to link with your account.",
                            color = Color(0xFF475569),
                            fontSize = 13.sp,
                            modifier = Modifier.padding(bottom = 12.dp)
                        )

                        val textFieldColors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = Color(0xFF0F172A),
                            unfocusedTextColor = Color(0xFF0F172A),
                            disabledTextColor = Color(0xFF0F172A),
                            disabledBorderColor = Color(0xFF94A3B8),
                            disabledLabelColor = Color(0xFF475569),
                            focusedBorderColor = Color(0xFF4F46E5),
                            unfocusedBorderColor = Color(0xFFCBD5E1),
                            cursorColor = Color(0xFF4F46E5)
                        )

                        // Full Name
                        OutlinedTextField(
                            value = profileCompleteName,
                            onValueChange = { profileCompleteName = it },
                            label = { Text("Full Name", color = Color(0xFF64748B)) },
                            colors = textFieldColors,
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )

                        Spacer(modifier = Modifier.height(8.dp))

                        // Phone Number
                        OutlinedTextField(
                            value = profileCompletePhone,
                            onValueChange = { profileCompletePhone = it },
                            label = { Text("Phone Number (+ prefix)", color = Color(0xFF64748B)) },
                            colors = textFieldColors,
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                            modifier = Modifier.fillMaxWidth()
                        )

                        Spacer(modifier = Modifier.height(8.dp))

                        // Mandatory Password
                        OutlinedTextField(
                            value = profileCompletePassword,
                            onValueChange = { profileCompletePassword = it },
                            label = { Text("Set Password (Required)", color = Color(0xFF64748B)) },
                            colors = textFieldColors,
                            singleLine = true,
                            visualTransformation = if (profileCompletePasswordVisible) VisualTransformation.None else PasswordVisualTransformation(),
                            trailingIcon = {
                                Text(
                                    text = if (profileCompletePasswordVisible) "HIDE" else "SHOW",
                                    color = Color(0xFF4F46E5),
                                    modifier = Modifier
                                        .padding(end = 12.dp)
                                        .clickable { profileCompletePasswordVisible = !profileCompletePasswordVisible },
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 11.sp
                                )
                            },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            modifier = Modifier.fillMaxWidth()
                        )

                        Spacer(modifier = Modifier.height(16.dp))

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            TextButton(
                                onClick = {
                                    firebaseManager.signOut()
                                    showCompleteProfileDialog = false
                                }
                            ) {
                                Text("Cancel", color = Color(0xFF64748B))
                            }

                            Spacer(modifier = Modifier.width(8.dp))

                            Button(
                                onClick = {
                                    if (profileCompleteName.isBlank() || profileCompletePhone.isBlank() || profileCompletePassword.isBlank()) {
                                        Toast.makeText(context, "Name, Phone, and Password cannot be empty.", Toast.LENGTH_SHORT).show()
                                        return@Button
                                    }
                                    if (profileCompletePassword.length < 6) {
                                        Toast.makeText(context, "Password must be at least 6 characters.", Toast.LENGTH_SHORT).show()
                                        return@Button
                                    }

                                    isLoading = true
                                    firebaseManager.checkPhoneExistsExcludingUser(
                                         profileCompletePhone,
                                         firebaseManager.firebaseAuth?.currentUser?.uid ?: ""
                                     ) { exists ->
                                        if (exists) {
                                            isLoading = false
                                            Toast.makeText(context, "This phone number is already registered to another account.", Toast.LENGTH_LONG).show()
                                        } else {
                                            isLoading = false
                                            startPhoneVerification(profileCompletePhone, "COMPLETE_PROFILE") {
                                                Toast.makeText(context, it, Toast.LENGTH_LONG).show()
                                            }
                                        }
                                    }
                                },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = Color(0xFF4F46E5),
                                    disabledContainerColor = Color(0xFF4F46E5).copy(alpha = 0.5f)
                                ),
                                enabled = !isLoading
                            ) {
                                if (isLoading) {
                                    CircularProgressIndicator(modifier = Modifier.size(16.dp), color = Color.White, strokeWidth = 2.dp)
                                } else {
                                    Text("Verify & Complete", color = Color.White, fontWeight = FontWeight.Bold)
                                }
                            }
                        }
                    }
                }
            }
        }

        if (showStandardOtpDialog) {
            StandardOtpVerificationDialog(
                phoneNumber = standardOtpPhone,
                resendCountdown = standardOtpResendCountdown,
                isLoading = isLoading,
                onVerify = { code ->
                    isLoading = true
                    firebaseManager.verifyOtpCode(code) { verifySuccess, verifyMsg ->
                        if (verifySuccess) {
                            // Same completion path the auto-retrieval route uses.
                            completeVerifiedPhoneFlow(standardOtpFlow, standardOtpPhone)
                        } else {
                            isLoading = false
                            Toast.makeText(context, verifyMsg, Toast.LENGTH_LONG).show()
                        }
                    }
                },
                onResend = {
                    val act = activity
                    if (act != null) {
                        isLoading = true
                        // forceResend uses the stored token, so this is a true resend
                        // rather than a fresh verification session.
                        firebaseManager.sendOtpCode(
                            phoneNumber = standardOtpPhone,
                            activity = act,
                            forceResend = true,
                            onAutoVerified = {
                                otpAutoVerified = true
                                completeVerifiedPhoneFlow(standardOtpFlow, standardOtpPhone)
                            }
                        ) { success, msg ->
                            isLoading = false
                            if (success) {
                                standardOtpResendCountdown = 60
                                Toast.makeText(context, "Verification code resent.", Toast.LENGTH_SHORT).show()
                            } else {
                                Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                            }
                        }
                    } else {
                        Toast.makeText(context, "Activity not found. Cannot resend code.", Toast.LENGTH_LONG).show()
                    }
                },
                onDismiss = {
                    showStandardOtpDialog = false
                }
            )
        }
    }
}
@Composable
fun StandardOtpVerificationDialog(
    phoneNumber: String,
    resendCountdown: Int,
    isLoading: Boolean,
    onVerify: (String) -> Unit,
    onResend: () -> Unit,
    onDismiss: () -> Unit
) {
    var otpText by remember { mutableStateOf("") }
    val context = LocalContext.current
    
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Card(
            modifier = Modifier
                .fillMaxWidth(0.9f)
                .wrapContentHeight()
                .padding(16.dp),
            shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(containerColor = Color.White),
            elevation = CardDefaults.cardElevation(defaultElevation = 8.dp)
        ) {
            Column(
                modifier = Modifier
                    .padding(20.dp)
                    .animateContentSize(),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Verify Phone Number",
                        fontWeight = FontWeight.Bold,
                        color = Color(0xFF0F172A),
                        fontSize = 18.sp
                    )
                    IconButton(onClick = onDismiss) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "Close",
                            tint = Color(0xFF64748B)
                        )
                    }
                }
                
                Spacer(modifier = Modifier.height(8.dp))
                
                Text(
                    text = "A 6-digit OTP verification code has been sent to standard SMS on $phoneNumber. Enter the code below to verify your phone ownership.",
                    color = Color(0xFF475569),
                    fontSize = 13.sp,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(bottom = 16.dp)
                )
                
                OutlinedTextField(
                    value = otpText,
                    onValueChange = {
                        if (it.length <= 6 && it.all { char -> char.isDigit() }) {
                            otpText = it
                        }
                    },
                    label = { Text("6-Digit OTP Code", color = Color(0xFF64748B)) },
                    placeholder = { Text("123456", color = Color(0xFF94A3B8)) },
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = Color(0xFF0F172A),
                        unfocusedTextColor = Color(0xFF0F172A),
                        focusedBorderColor = Color(0xFF4F46E5),
                        unfocusedBorderColor = Color(0xFFCBD5E1),
                        cursorColor = Color(0xFF4F46E5)
                    ),
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth()
                )
                
                Spacer(modifier = Modifier.height(16.dp))
                
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextButton(
                        onClick = onResend,
                        enabled = resendCountdown == 0 && !isLoading
                    ) {
                        Text(
                            text = if (resendCountdown > 0) "Resend in ${resendCountdown}s" else "Resend SMS Code",
                            color = if (resendCountdown > 0) Color(0xFF64748B) else Color(0xFF4F46E5),
                            fontWeight = FontWeight.Bold,
                            fontSize = 13.sp
                        )
                    }
                    
                    Button(
                        onClick = {
                            if (otpText.length == 6) {
                                onVerify(otpText)
                            }
                        },
                        enabled = otpText.length == 6 && !isLoading,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color(0xFF4F46E5),
                            disabledContainerColor = Color(0xFF4F46E5).copy(alpha = 0.5f)
                        )
                    ) {
                        if (isLoading) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                color = Color.White,
                                strokeWidth = 2.dp
                            )
                        } else {
                            Text("Verify Code", color = Color.White, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        }
    }
}
