package com.barrandfarm.podwash.ui.components

import android.text.InputType
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.compose.runtime.Composable
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.PlatformTextInputMethodRequest

/**
 * Text fields inside [content] ask the keyboard for no suggestions and no learning.
 * `KeyboardOptions(autoCorrectEnabled = false)` only drops the auto-correct flag, and Gboard
 * still offered a composing suggestion that merged a previous word into the next entry
 * ("memphis trump", on-device run, December 8). Text-class fields only.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun NoSuggestionsTextInput(content: @Composable () -> Unit) {
    InterceptPlatformTextInput(
        interceptor = { request, nextHandler ->
            val modified = object : PlatformTextInputMethodRequest {
                override fun createInputConnection(outAttributes: EditorInfo): InputConnection {
                    val connection = request.createInputConnection(outAttributes)
                    outAttributes.inputType = noSuggestionsInputType(outAttributes.inputType)
                    outAttributes.imeOptions = outAttributes.imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
                    return connection
                }
            }
            nextHandler.startInputMethod(modified)
        },
        content = content
    )
}

/** Adds the no-suggestions flag and removes auto-correct and auto-complete, for text fields. */
internal fun noSuggestionsInputType(inputType: Int): Int {
    if (inputType and InputType.TYPE_MASK_CLASS != InputType.TYPE_CLASS_TEXT) return inputType
    return (inputType or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS) and
        (InputType.TYPE_TEXT_FLAG_AUTO_CORRECT or InputType.TYPE_TEXT_FLAG_AUTO_COMPLETE).inv()
}
