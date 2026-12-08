package com.igor.breedai

import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.lifecycle.ViewModelProvider
import com.igor.breedai.data.SituacaoPlanta
import com.igor.breedai.ui.theme.BreedAITheme
import com.igor.breedai.userinterface.BreedAIAppShell
import com.igor.breedai.userinterface.CaixaAuditavel
import com.igor.breedai.userinterface.VolumeShutterBridge
import com.igor.breedai.userinterface.rotuloAmigavel
import com.igor.breedai.viewmodel.BreedAIViewModel
import java.util.Locale

internal fun formatarDiagnosticoRegistro(
    situacao: SituacaoPlanta,
    motivoNaoAval: String,
    totalObjetos: Int,
    caixas: List<CaixaAuditavel>
): String = when (situacao) {
    SituacaoPlanta.NORMAL -> {
        val contagemClasses = caixas
            .groupingBy { rotuloAmigavel(it.rotulo) }
            .eachCount()
        val temClasseEspecifica = caixas.any { c ->
            val low = c.rotulo.trim().lowercase(Locale.ROOT)
            low.isNotEmpty() && low != "cacau" && low != "fruto" && low != "objeto"
        }
        if ((contagemClasses.size > 1 || temClasseEspecifica) && contagemClasses.isNotEmpty()) {
            val resumo = contagemClasses.entries.joinToString(", ") { "${it.key}: ${it.value}" }
            "$totalObjetos ($resumo)"
        } else {
            totalObjetos.toString()
        }
    }
    SituacaoPlanta.SEM_FRUTOS -> "Sem Frutos (0)"
    SituacaoPlanta.NAO_AVALIAVEL -> "Não avaliável ($motivoNaoAval)"
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val viewModel = ViewModelProvider(this)[BreedAIViewModel::class.java]
        setContent {
            BreedAITheme {
                Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    BreedAIAppShell(viewModel = viewModel)
                }
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if ((keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) &&
            (event == null || event.repeatCount == 0)
        ) {
            val tratado = VolumeShutterBridge.onShutter?.invoke() == true
            if (tratado) return true
        }
        return super.onKeyDown(keyCode, event)
    }
}
