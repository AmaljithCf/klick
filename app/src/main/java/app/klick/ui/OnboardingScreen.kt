package app.klick.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.klick.crypto.LocalIdentity

@Composable
fun OnboardingScreen(
    identity: LocalIdentity?,
    onComplete: (String) -> Unit,
    onRequestRestoreBackup: () -> Unit
) {
    var callsign by remember { mutableStateOf("") }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(RadioColors.Pine)
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(horizontal = 26.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.SpaceBetween
    ) {
        Column {
            Spacer(Modifier.height(34.dp))
            BrandMark(48)
            Spacer(Modifier.height(52.dp))
            Text(
                text = "Your voice,\nup close.",
                color = RadioColors.Cream,
                fontSize = 42.sp,
                lineHeight = 47.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = (-1.6).sp
            )
            Spacer(Modifier.height(14.dp))
            Text(
                text = "A serverless, end-to-end encrypted walkie-talkie for friends who pair once in person.",
                color = RadioColors.Muted,
                fontSize = 15.sp,
                lineHeight = 23.sp
            )
            Spacer(Modifier.height(44.dp))
            Text(
                text = "YOUR CALLSIGN",
                color = RadioColors.Muted,
                fontSize = 11.sp,
                letterSpacing = 1.1.sp,
                fontWeight = FontWeight.Medium
            )
            Spacer(Modifier.height(10.dp))
            OutlinedTextField(
                value = callsign,
                onValueChange = { callsign = it.take(24) },
                singleLine = true,
                placeholder = { Text("e.g. Nomad-7 or Maya", color = RadioColors.Muted) },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(15.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedTextColor = RadioColors.Cream,
                    unfocusedTextColor = RadioColors.Cream,
                    focusedBorderColor = RadioColors.Lime,
                    unfocusedBorderColor = RadioColors.PineLine,
                    cursorColor = RadioColors.Lime
                )
            )
            Spacer(Modifier.height(18.dp))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(RadioColors.PineRaised)
                    .border(1.dp, RadioColors.PineLine, RoundedCornerShape(14.dp))
                    .padding(14.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "Your private keys live on this phone",
                        color = RadioColors.Lime,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                Spacer(Modifier.height(5.dp))
                Text(
                    text = "Created inside your phone's secure hardware, so there's no account, phone number or email to sign up for.",
                    color = RadioColors.Muted,
                    fontSize = 12.sp,
                    lineHeight = 17.sp
                )
            }
        }

        Column(modifier = Modifier.padding(top = 36.dp, bottom = 22.dp)) {
            PrimaryRadioButton(
                label = "Enter Klick",
                enabled = callsign.isNotBlank(),
                onClick = { onComplete(callsign) }
            )
            Spacer(Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center
            ) {
                TextButton(onClick = onRequestRestoreBackup) {
                    Text(
                        text = "Restore a backup",
                        color = RadioColors.Muted,
                        fontSize = 12.sp
                    )
                }
            }
        }
    }
}
