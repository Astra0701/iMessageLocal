package com.example.imessagelocal.ui

import android.app.Application
import android.telephony.SmsManager
import android.provider.Telephony
import android.provider.ContactsContract
import android.net.Uri
import android.os.Build
import android.app.PendingIntent
import android.content.Intent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.imessagelocal.Notifier
import com.example.imessagelocal.data.AppDatabase
import com.example.imessagelocal.data.ChatRepository
import com.example.imessagelocal.data.ConversationEntity
import com.example.imessagelocal.data.MessageEntity
import com.example.imessagelocal.data.Prefs
import com.example.imessagelocal.data.Settings
import com.example.imessagelocal.data.ScheduledSmsEntity
import android.app.AlarmManager
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

@OptIn(ExperimentalCoroutinesApi::class)
class AppViewModel(app: Application) : AndroidViewModel(app) {
    private val repo = ChatRepository(AppDatabase.get(app).chatDao())
    private val prefs = Prefs(app)

    var smsStatus by mutableStateOf("")
        private set

    var settings by mutableStateOf(prefs.load())
        private set

    private val query = MutableStateFlow("")
    private val categoryMask = MutableStateFlow(settings.smsCategoryMask)
    private val openId = MutableStateFlow<Long?>(null)
    val openConversationId: StateFlow<Long?> = openId.asStateFlow()

    val conversations: StateFlow<List<ConversationEntity>> = query
        .flatMapLatest { q -> combine(repo.conversations(q), categoryMask) { list, mask -> if (mask == 63) list else list.filter { categoryEnabled(mask, smsCategory(it.lastText)) } } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val everything: StateFlow<List<ConversationEntity>> = repo.allConversations()
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val allConversations: StateFlow<List<ConversationEntity>> = everything

    val messages: StateFlow<List<MessageEntity>> = openId
        .flatMapLatest { id -> if (id == null) flowOf(emptyList()) else repo.messages(id) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val scheduledMessages: StateFlow<List<ScheduledSmsEntity>> = openId
        .flatMapLatest { id -> if (id == null) flowOf(emptyList()) else repo.scheduledMessages(id) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    fun updateSettings(s: Settings) {
        settings = s
        categoryMask.value = s.smsCategoryMask
        prefs.save(s)
    }

    fun setQuery(q: String) {
        query.value = q
    }

    fun open(id: Long?) {
        openId.value = id
        if (id != null) viewModelScope.launch { repo.markRead(id) }
    }

    fun moveConversationToFolder(id: Long, folder: String) {
        viewModelScope.launch { repo.moveConversationToFolder(id, folder) }
    }

    fun markAllConversationsRead() {
        viewModelScope.launch { repo.markAllRead() }
    }

    fun markConversationRead(id: Long) {
        viewModelScope.launch { repo.markRead(id) }
    }

    fun permanentlyDeleteConversation(id: Long) {
        viewModelScope.launch { repo.deleteConversation(id) }
    }

    fun conversationName(id: Long): String =
        everything.value.firstOrNull { it.id == id }?.name.orEmpty()

    fun conversationNumber(id: Long): String =
        everything.value.firstOrNull { it.id == id }?.phoneNumber.orEmpty()

    fun lookupSavedContactName(phoneNumber: String): String? = findSavedContactName(phoneNumber)

    fun adjustFontScale(delta: Float) {
        val next = (settings.fontScale + delta).coerceIn(0.8f, 1.6f)
        updateSettings(settings.copy(fontScale = next))
    }

    fun createConversation(name: String, phoneNumber: String) {
        val clean = name.trim()
        if (clean.isEmpty()) return
        viewModelScope.launch { openId.value = repo.createConversation(clean, phoneNumber.trim()) }
    }

    fun send(conversationId: Long, text: String, replyTo: MessageEntity?) {
        viewModelScope.launch { repo.addMessage(conversationId, text, isOutgoing = true, replyTo = replyTo) }
    }

    fun sendSms(conversationId: Long, text: String, replyTo: MessageEntity?) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        viewModelScope.launch {
            var recordedMessageId = -1L
            try {
                val conversation = repo.getConversation(conversationId)
                val number = conversation?.phoneNumber.orEmpty()
                if (number.isBlank()) { smsStatus = "برای این گفتگو شماره تلفن ثبت نشده است."; return@launch }
                val chosenSubId = conversation?.simSubscriptionId?.takeIf { it >= 0 }
                    ?: settings.defaultSimSubscriptionId.takeIf { it >= 0 }
                val subId = chosenSubId
                val manager = if (subId != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1) {
                    SmsManager.getSmsManagerForSubscriptionId(subId)
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    getApplication<Application>().getSystemService(SmsManager::class.java)
                } else {
                    @Suppress("DEPRECATION") SmsManager.getDefault()
                }
                val messageId = repo.recordOutgoing(conversationId, clean, subId)
                recordedMessageId = messageId
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                fun callback(action: String, requestCode: Int) = PendingIntent.getBroadcast(
                    getApplication(), requestCode,
                    Intent(getApplication(), com.example.imessagelocal.SmsStatusReceiver::class.java)
                        .setAction(action).putExtra("message_id", messageId), flags,
                )
                val parts = manager.divideMessage(clean)
                if (parts.size > 1) {
                    val sentCallbacks = ArrayList<PendingIntent>()
                    val deliveryCallbacks = ArrayList<PendingIntent>()
                    parts.indices.forEach { index ->
                        sentCallbacks.add(callback("com.example.imessagelocal.SMS_SENT", messageId.toInt() + index))
                        deliveryCallbacks.add(callback("com.example.imessagelocal.SMS_DELIVERED", messageId.toInt() + 100000 + index))
                    }
                    manager.sendMultipartTextMessage(number, null, parts, sentCallbacks, deliveryCallbacks)
                } else manager.sendTextMessage(
                    number, null, clean,
                    callback("com.example.imessagelocal.SMS_SENT", messageId.toInt()),
                    callback("com.example.imessagelocal.SMS_DELIVERED", messageId.toInt() + 100000),
                )
                smsStatus = "در انتظار نتیجه شبکه اپراتور…"
            } catch (e: SecurityException) {
                if (recordedMessageId >= 0L) repo.updateDelivery(recordedMessageId, "FAILED")
                smsStatus = "مجوز ارسال پیامک داده نشده است."
            } catch (e: Exception) {
                if (recordedMessageId >= 0L) repo.updateDelivery(recordedMessageId, "FAILED")
                smsStatus = "ارسال ناموفق: ${e.message ?: "خطای نامشخص"}"
            }
        }
    }

    private fun findSavedContactName(address: String): String? {
        if (address.isBlank()) return null
        return try {
            val lookupUri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(address))
            getApplication<Application>().contentResolver.query(
                lookupUri,
                arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME),
                null, null, null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0)?.takeIf { it.isNotBlank() } else null
            }
        } catch (_: Exception) { null }
    }

    fun restorePreviousMessages() {
        val context = getApplication<Application>()
        if (Telephony.Sms.getDefaultSmsPackage(context) != context.packageName) {
            smsStatus = "برای بازیابی پیام‌های قبلی، ابتدا A SMS را برنامه پیش‌فرض پیامک کنید."
            return
        }
        viewModelScope.launch {
            try {
                var imported = 0
                val projection = arrayOf(Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.DATE, Telephony.Sms.TYPE)
                context.contentResolver.query(Telephony.Sms.CONTENT_URI, projection, null, null, Telephony.Sms.DATE + " ASC")?.use { cursor ->
                    val addressCol = cursor.getColumnIndexOrThrow(Telephony.Sms.ADDRESS)
                    val bodyCol = cursor.getColumnIndexOrThrow(Telephony.Sms.BODY)
                    val dateCol = cursor.getColumnIndexOrThrow(Telephony.Sms.DATE)
                    val typeCol = cursor.getColumnIndexOrThrow(Telephony.Sms.TYPE)
                    while (cursor.moveToNext()) {
                        val type = cursor.getInt(typeCol)
                        if (type == Telephony.Sms.MESSAGE_TYPE_INBOX || type == Telephony.Sms.MESSAGE_TYPE_SENT ||
                            type == Telephony.Sms.MESSAGE_TYPE_OUTBOX || type == Telephony.Sms.MESSAGE_TYPE_FAILED ||
                            type == Telephony.Sms.MESSAGE_TYPE_QUEUED) {
                            val address = cursor.getString(addressCol).orEmpty()
                            val contactName = findSavedContactName(address)
                            repo.importSms(address, cursor.getString(bodyCol).orEmpty(),
                                cursor.getLong(dateCol), type != Telephony.Sms.MESSAGE_TYPE_INBOX, contactName)
                            imported++
                        }
                    }
                }
                smsStatus = "بازیابی پیام‌ها انجام شد. $imported پیام بررسی شد."
            } catch (e: SecurityException) {
                smsStatus = "دسترسی خواندن پیامک‌ها داده نشده است."
            } catch (e: Exception) {
                smsStatus = "بازیابی ناموفق بود: ${e.message ?: "خطای نامشخص"}"
            }
        }
    }

    fun clearSmsStatus() { smsStatus = "" }

    fun scheduleSms(conversationId: Long, text: String, scheduledAt: Long) {
        val clean = text.trim()
        if (clean.isEmpty() || scheduledAt <= System.currentTimeMillis()) return
        viewModelScope.launch {
            val conversation = repo.getConversation(conversationId) ?: return@launch
            if (conversation.phoneNumber.isBlank()) { smsStatus = "برای این گفتگو شماره تلفن ثبت نشده است."; return@launch }
            val subId = conversation.simSubscriptionId?.takeIf { it >= 0 } ?: settings.defaultSimSubscriptionId.takeIf { it >= 0 }
            val id = repo.addScheduledSms(conversationId, conversation.phoneNumber, clean, scheduledAt, subId)
            val alarmIntent = Intent(getApplication(), com.example.imessagelocal.ScheduledSmsReceiver::class.java).putExtra("schedule_id", id)
            val pending = PendingIntent.getBroadcast(getApplication(), id.toInt(), alarmIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            getApplication<Application>().getSystemService(AlarmManager::class.java).setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, scheduledAt, pending)
            smsStatus = "پیام برای زمان انتخاب‌شده زمان‌بندی شد."
        }
    }

    fun cancelScheduledSms(id: Long) { viewModelScope.launch { repo.cancelScheduledSms(id) } }

    fun logIncoming(conversationId: Long, text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        val name = conversationName(conversationId)
        viewModelScope.launch {
            repo.addMessage(conversationId, clean, isOutgoing = false)
            Notifier.notifyIncoming(getApplication(), name, clean, withSound = settings.sound, soundUri = settings.notificationSoundUri)
        }
    }

    fun editMessage(message: MessageEntity, text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        viewModelScope.launch { repo.editMessage(message, clean) }
    }

    fun deleteMessage(message: MessageEntity) {
        viewModelScope.launch { repo.deleteMessage(message) }
    }

    fun toggleMessagePin(message: MessageEntity) {
        viewModelScope.launch { repo.toggleMessagePin(message) }
    }

    fun togglePin(conversation: ConversationEntity) {
        viewModelScope.launch { repo.togglePin(conversation) }
    }

    fun setConversationSim(id: Long, subId: Int?) { viewModelScope.launch { repo.setConversationSim(id, subId) } }

    fun deleteConversation(id: Long) {
        viewModelScope.launch {
            repo.deleteConversation(id)
            if (openId.value == id) openId.value = null
        }
    }
}

private fun categoryEnabled(mask: Int, category: Int): Boolean = (mask and (1 shl category)) != 0

/**
 * Heuristic classification for Persian/English SMS. Keep it local, deterministic,
 * and bias toward specific categories instead of the personal-message fallback.
 */
private fun smsCategory(text: String): Int {
    val t = text.lowercase()
        .replace('ي', 'ی')
        .replace('ك', 'ک')
        .replace('ة', 'ه')
        .replace(Regex("[\\u064B-\\u065F\\u0670\\u200C\\u200D\\uFEFF]"), "")
        .map { ch -> when (ch) {
            in '۰'..'۹' -> ('0'.code + (ch.code - '۰'.code)).toChar()
            in '٠'..'٩' -> ('0'.code + (ch.code - '٠'.code)).toChar()
            else -> ch
        } }.joinToString("")
        .replace(Regex("\\s+"), " ")

    fun containsAny(words: List<String>) = words.any { it in t }

    val suspicious = containsAny(listOf(
        "کلاهبرداری", "مشکوک", "فیشینگ", "برنده شدی", "برنده جایزه",
        "جایزه نقدی", "روی لینک کلیک", "کلیک کنید", "ارسال اطلاعات",
        "اطلاعات بانکی", "حساب شما مسدود", "فوری وارد", "تایید هویت",
        "suspicious", "phishing", "scam", "you won", "claim prize",
        "click here", "verify your account", "account suspended"
    )) || (("http://" in t || "https://" in t) && containsAny(listOf("جایزه", "برنده", "مسدود", "فوری", "verify", "claim")))

    val otpContext = containsAny(listOf(
        "رمز یکبار مصرف", "رمز یک بار مصرف", "رمز پویا", "رمز ورود", "رمز پیامکی",
        "کد تایید", "کد تأیید", "کد ورود", "کد امنیتی", "کد اعتبارسنجی",
        "کد فعال سازی", "کد فعالسازی", "verification code", "verify code",
        "one time password", "one-time password", "otp", "login code",
        "security code", "authentication code", "passcode", "confirm code",
        "is your code", "use this code"
    ))
    val codePattern = Regex("\\b\\d{4,8}\\b").containsMatchIn(t)
    val bankContext = containsAny(listOf(
        "بانک", "بانک ملت", "بانک ملی", "بانک صادرات", "بانک سپه",
        "بانک تجارت", "بانک پاسارگاد", "بانک سامان", "بانک پارسیان",
        "بانک شهر", "بانک رفاه", "بانک کشاورزی", "بانک مسکن", "بانک آینده",
        "بانک اقتصاد نوین", "بانک گردشگری", "بانک ایران زمین", "بانک قرض الحسنه مهر",
        "بانک رسالت", "شاپرک", "پرداخت الکترونیک", "درگاه پرداخت",
        "برداشت", "واریز", "مانده", "موجودی", "تراکنش", "خرید موفق",
        "خرید اینترنتی", "کارت به کارت", "انتقال وجه", "شماره کارت", "شماره حساب",
        "پرداخت موفق", "پرداخت ناموفق", "درخواست برداشت", "رمز دوم", "bank",
        "transaction", "balance", "withdrawal", "deposit", "payment"
    ))
    val promotional = containsAny(listOf(
        "تخفیف", "فروش ویژه", "جشنواره", "پیشنهاد ویژه", "کد تخفیف",
        "خرید کنید", "همین حالا سفارش", "ارسال رایگان", "هدیه خرید",
        "لغو ۱۱", "لغو 11", "لغو پیامک", "تخفیف ویژه", "خرید اول",
        "باشگاه مشتریان", "عضویت ویژه", "فروشگاه", "promo", "discount", "sale",
        "special offer", "limited offer", "free delivery", "unsubscribe"
    ))
    val service = containsAny(listOf(
        "اطلاعیه", "اطلاع رسانی", "اطلاع‌رسانی", "ثبت نام", "ثبت‌نام",
        "درخواست شما", "پیگیری", "کد رهگیری", "نوبت", "قبض", "بیمه",
        "سامانه", "وضعیت سفارش", "ارسال مرسوله", "تحویل مرسوله", "کد پستی",
        "کد پیگیری", "شماره پیگیری", "نوبت دهی", "پرونده", "service",
        "notification", "tracking", "appointment", "your request"
    ))

    return when {
        suspicious -> 5
        otpContext || (codePattern && containsAny(listOf("رمز", "کد", "login", "verify", "auth"))) -> 2
        bankContext -> 1
        promotional -> 3
        service -> 4
        else -> 0
    }
}
