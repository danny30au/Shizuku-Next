package moe.shizuku.manager.home

import android.annotation.SuppressLint
import android.app.Application
import android.app.Dialog
import android.content.ActivityNotFoundException
import android.content.DialogInterface
import android.content.Intent
import android.os.Build.VERSION_CODES
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.LayoutInflater
import android.widget.Toast
import androidx.annotation.RequiresApi
import androidx.appcompat.app.AlertDialog
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.FragmentManager
import androidx.fragment.app.viewModels
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.viewModelScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import moe.shizuku.manager.R
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.adb.*
import moe.shizuku.manager.databinding.AdbPairDialogBinding
import moe.shizuku.manager.receiver.ShizukuReceiverStarter
import moe.shizuku.manager.utils.SettingsHelper
import moe.shizuku.manager.utils.SettingsPage
import java.net.ConnectException

@RequiresApi(VERSION_CODES.R)
class AdbPairDialogFragment : DialogFragment() {

    private var _binding: AdbPairDialogBinding? = null

    /** Run when the dialog closes, including a successful pairing. */
    var dismissAction: (() -> Unit)? = null

    private val viewModel: ViewModel by viewModels()

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val context = requireContext()
        val dialogBinding = AdbPairDialogBinding.inflate(LayoutInflater.from(context))
        _binding = dialogBinding

        val builder = MaterialAlertDialogBuilder(context).apply {
            setTitle(R.string.dialog_adb_pairing_title)
            setView(dialogBinding.root)
            setNegativeButton(android.R.string.cancel, null)
            setPositiveButton(android.R.string.ok, null)
        }
        val dialog = builder.create()
        dialog.setCanceledOnTouchOutside(false)
        dialog.setOnShowListener { onDialogShow(dialog) }
        return dialog
    }

    private var observingPort = false

    private fun onDialogShow(dialog: AlertDialog) {
        val binding = _binding ?: return
        binding.pairingCode.editText?.doAfterTextChanged {
            _binding?.pairingCode?.error = null
        }

        binding.pairingCode.error = null

        binding.developerOptions.setOnClickListener {
            SettingsHelper.launchOrHighlightWirelessDebugging(it.context)
        }

        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val currentBinding = _binding ?: return@setOnClickListener
            val context = it.context
            val port = currentBinding.port.editText?.text?.toString()?.trim()?.toIntOrNull() ?: -1
            if (port > 65535 || port < 1) {
                currentBinding.port.error = context.getString(R.string.dialog_adb_invalid_port)
                return@setOnClickListener
            }

            val password = currentBinding.pairingCode.editText?.text?.toString().orEmpty()

            viewModel.run(port, password)
        }

        // Discovery normally fills this in. When it finds nothing, the port shown in the
        // system pairing dialog can be typed instead, so the field stays usable either way.
        if (!observingPort) {
            observingPort = true
            viewModel.port.observe(this) { port ->
                val field = _binding?.port?.editText ?: return@observe
                if (port > 0 && field.text.isNullOrEmpty()) {
                    field.setText(port.toString())
                }
            }
        }
    }

    override fun onActivityCreated(savedInstanceState: Bundle?) {
        super.onActivityCreated(savedInstanceState)

        viewModel.result.observe(this) {
            if (it == null) {
                dismissAllowingStateLoss()
            } else {
                val ctx = context ?: return@observe
                when (it) {
                    is ConnectException -> {
                        _binding?.port?.error = ctx.getString(R.string.cannot_connect_port)
                    }
                    is AdbInvalidPairingCodeException -> {
                        _binding?.pairingCode?.error = ctx.getString(R.string.paring_code_is_wrong)
                    }
                    is AdbKeyException -> {
                        Toast.makeText(ctx, ctx.getString(R.string.adb_error_key_store), Toast.LENGTH_LONG)
                            .apply { setGravity(Gravity.CENTER, 0, 0) }.show()
                    }
                }
            }
        }
    }

    fun show(fragmentManager: FragmentManager) {
        if (fragmentManager.isStateSaved) return
        show(fragmentManager, javaClass.simpleName)
    }

    override fun onDismiss(dialog: DialogInterface) {
        super.onDismiss(dialog)
        dismissAction?.invoke()
    }

    override fun onDestroyView() {
        _binding = null
        observingPort = false
        super.onDestroyView()
    }

    override fun onDetach() {
        dismissAction = null
        super.onDetach()
    }

    override fun getDialog(): AlertDialog? {
        return super.getDialog() as AlertDialog?
    }
}

@SuppressLint("NewApi")
class ViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext = getApplication<Application>().applicationContext

    private val _result = MutableLiveData<Throwable?>()
    val result = _result as LiveData<Throwable?>

    private val _port = MutableLiveData<Int>()
    val port = _port as LiveData<Int>

    @Volatile
    private var resolvedHost: String = "127.0.0.1"

    private val adbMdns: AdbMdns = AdbMdns(appContext, AdbMdns.TLS_PAIRING) {
        if (it.second > 0) resolvedHost = it.first
        _port.postValue(it.second)
    }

    init {
        adbMdns.start()
    }

    fun run(port: Int, password: String) {
        // Tied to the view model: a dialog that closes takes its pairing attempt with it, so a
        // late success cannot start the server after the user gave up.
        viewModelScope.launch(Dispatchers.IO) {
            val host = resolvedHost

            val key = try {
                AdbKey.loadOrCached(ShizukuSettings.getPreferences(), "shizuku")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                e.printStackTrace()
                _result.postValue(AdbKeyException(e))
                return@launch
            }

            val client = AdbPairingClient(host, port, password, key)
            val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
                if (cause != null) client.closeSocket()
            }
            val pairResult = try {
                runCatching { client.use { it.start() } }
            } finally {
                cancelHandle?.dispose()
            }
            pairResult.onFailure {
                if (it is CancellationException) throw it
                if (!isActive) return@launch
                _result.postValue(it)
                it.printStackTrace()
            }.onSuccess {
                if (!it || !isActive) return@onSuccess

                // The device accepted this app's key, so a pairing there is no longer offered.
                ShizukuSettings.setAdbPaired(true)
                // And the pairing was the last thing between the user and a start, so start
                // instead of sending them back to tap Start again.
                ShizukuReceiverStarter.start(
                    appContext,
                    reason = "pairing-dialog",
                    startMethod = ShizukuSettings.StartMethod.WIRELESS,
                    replaceInFlight = true
                )
                _result.postValue(null)
            }
        }
    }

    override fun onCleared() {
        super.onCleared()
        adbMdns.stop()
    }
}
