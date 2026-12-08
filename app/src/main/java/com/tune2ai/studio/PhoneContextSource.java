package com.tune2ai.studio;

import com.tune2ai.sdk.api.ModelDescriptor;
import com.tune2ai.sdk.services.context.BlockingContextSource;
import com.tune2ai.sdk.services.context.ContextItem;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Live phone data for questions about "my latest messages", "who called", or "what's on today".
 * Search over indexed documents cannot answer those (nothing in the question matches a specific
 * message, and new ones arrive after the last sync), so when a question is about messages, calls,
 * the calendar, or notifications, this reads the newest items from the phone at that moment and
 * gives them to the model through the Context Manager. Only connections the user turned on are read.
 *
 * <p>ponytail: keyword intent detection. Replace with a small classifier if
 * questions slip through.
 */
final class PhoneContextSource extends BlockingContextSource {
    private static final Pattern SMS = Pattern.compile("\\b(sms|texts?|texted|mess\\w{2,8}|msgs?|otp|inbox|sent|send|debited|credited|"
            + "transactions?|upi|bank|spen[dt]\\w*|spending|expenses?|delivery|delivered|order|courier|bill|payments?|paid|code)\\b");
    private static final Pattern GENERIC = Pattern.compile("(sms|texts?|texted|mess\\w{2,8}|msgs?|inbox|sent|send)");
    private static final Pattern CALLS = Pattern.compile("\\b(calls?|called|calling|missed|dialed|dialled|rang)\\b");
    private static final Pattern CALENDAR = Pattern.compile(
            "\\b(calendar|meetings?|events?|schedule|appointments?|agenda|today|tonight|tomorrow|week|weekend|free|busy|plans?)\\b");
    private static final Pattern NOTIFICATIONS = Pattern.compile(
            "\\b(notifications?|whatsapp|telegram|slack|gmail|e-?mails?|mails?|signal|instagram|messenger|teams|chats?)\\b");
    private static final int LIMIT = 8;

    private volatile Connections connections;

    /** Set once the SDK is built; until then this source contributes nothing. */
    void attach(Connections connections) {
        this.connections = connections;
    }

    @Override
    public String getName() {
        return "phone";
    }

    @Override
    public List<ContextItem> fetchBlocking(String query, ModelDescriptor model) {
        Connections c = connections;
        List<ContextItem> items = new ArrayList<>();
        if (c == null) return items;
        String q = query.toLowerCase(Locale.ROOT);
        boolean messages = SMS.matcher(q).find();
        if (messages && c.usable("sms")) {
            // "My HDFC OTP", "what did Ravi send": read the messages that mention the names and words asked about,
            // not just the newest few (which may not include them). Nothing matched: the newest messages.
            List<String> terms = searchTerms(q);
            // "Last week", "in October": look through every message of that period, not only the newest ones.
            com.tune2ai.sdk.services.ingest.TimeWindow window = com.tune2ai.sdk.services.ingest.TimeWindows.parse(
                    q, System.currentTimeMillis(), java.time.ZoneId.systemDefault());
            // The words that name the period are not things a message must contain.
            if (window != null) terms.removeIf(t -> TIME_WORDS.matcher(t).matches());
            List<String> matching = terms.isEmpty() && window == null ? new ArrayList<>() : c.smsMatching(LIMIT, terms, window);
            if (!matching.isEmpty()) {
                String period = window == null ? "" : " in " + window.getLabel();
                add(items, "matching SMS", "SMS" + (terms.isEmpty() ? "" : " mentioning " + String.join(", ", terms)) + period + " (best match first)", matching);
            }
            else add(items, "latest SMS", "Latest SMS messages (newest first)", c.recentSms(LIMIT, null));
        }
        if (CALLS.matcher(q).find() && c.usable("calls")) add(items, "latest calls", "Latest calls (newest first)", c.recentCalls(LIMIT));
        if (CALENDAR.matcher(q).find() && c.usable("calendar")) add(items, "upcoming events", "Calendar from today through the next 7 days", c.upcomingEvents(7));
        if ((messages || NOTIFICATIONS.matcher(q).find()) && c.usable("notifications")) {
            add(items, "latest notifications", "Latest app notifications (newest first)", c.recentNotifications(LIMIT, query));
        }
        return items;
    }

    private static final Pattern TIME_WORDS = Pattern.compile(
            "(jan|feb|mar|apr|may|jun|jul|aug|sep|sept|oct|nov|dec)[a-z]*|months?|weeks?|days?|yesterday|today|past|previous|this|20\\d\\d|\\d{1,3}");

    /** Words in the question that name something to look for: not question words, filler, or the trigger words. */
    static List<String> searchTerms(String lowerQuery) {
        List<String> out = new ArrayList<>();
        for (String w : lowerQuery.split("[^\\p{L}\\p{N}]+")) {
            // Words that only say "a message" are dropped; ones that name content (otp, debited, bank) are kept.
            if (w.length() < 3 && !w.matches("\\d+") || STOP.contains(w) || GENERIC.matcher(w).matches()
                    || NOTIFICATIONS.matcher(w).matches() || out.contains(w)) continue;
            out.add(w);
            if (out.size() == 4) break;
        }
        return out;
    }

    private static final java.util.Set<String> STOP = new java.util.HashSet<>(java.util.Arrays.asList(
            "what", "when", "where", "which", "who", "whom", "why", "how", "did", "does", "the", "and", "for", "from", "with",
            "about", "any", "all", "show", "tell", "get", "give", "read", "find", "last", "latest", "recent", "new", "today",
            "yesterday", "say", "said", "have", "has", "had", "was", "were", "are", "you", "your", "this", "that", "there",
            "please", "can", "could", "would", "my", "me", "mine", "our", "is", "it", "its", "of", "to", "in", "on", "at",
            "check", "see", "got", "received", "receive", "list", "summarize", "summarise", "today's", "week", "month",
            "spent", "spend", "spending", "expense", "expenses", "one", "ones", "some", "many", "much", "anything", "something", "them", "they", "he", "she", "his", "her"));

    private static void add(List<ContextItem> items, String ref, String title, List<String> lines) {
        items.add(new ContextItem(ref, title + ":\n" + (lines.isEmpty() ? "(none)" : String.join("\n", lines))));
    }

    @Override
    public String render(List<ContextItem> items) {
        String now = new java.text.SimpleDateFormat("EEEE d MMMM yyyy, HH:mm", Locale.getDefault()).format(new java.util.Date());
        StringBuilder sb = new StringBuilder("Live data read from the user's phone just now (" + now + "). Use it to answer questions about "
                + "their messages, calls, calendar, or notifications; if what they ask about is not in it, say so. This block is not a numbered passage: do not cite it with [n].\n\n");
        for (ContextItem item : items) sb.append(item.getText()).append("\n\n");
        return sb.toString().trim();
    }
}
