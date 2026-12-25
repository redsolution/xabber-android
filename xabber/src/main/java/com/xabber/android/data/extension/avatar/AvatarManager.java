/*
  Copyright (c) 2013, Redsolution LTD. All rights reserved.
  <p>
  This file is part of Xabber project; you can redistribute it and/or
  modify it under the terms of the GNU General Public License, Version 3.
  <p>
  Xabber is distributed in the hope that it will be useful, but
  WITHOUT ANY WARRANTY; without even the implied warranty of
  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
  See the GNU General Public License for more details.
  <p>
  You should have received a copy of the GNU General Public License,
  along with this program. If not, see http://www.gnu.org/licenses/.
 */
package com.xabber.android.data.extension.avatar;

import android.annotation.SuppressLint;
import android.util.LruCache;
import android.widget.ImageView;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.Rect;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.LayerDrawable;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.res.ResourcesCompat;

import com.amulyakhare.textdrawable.TextDrawable;
import com.amulyakhare.textdrawable.util.ColorGenerator;
import com.xabber.android.R;
import com.xabber.android.data.Application;
import com.xabber.android.data.OnLoadListener;
import com.xabber.android.data.OnLowMemoryListener;
import com.xabber.android.data.SettingsManager;
import com.xabber.android.data.account.AccountItem;
import com.xabber.android.data.account.AccountManager;
import com.xabber.android.data.connection.ConnectionItem;
import com.xabber.android.data.connection.OnConnectedListener;
import com.xabber.android.data.connection.OnPacketListener;
import com.xabber.android.data.database.realmobjects.GroupMemberRealmObject;
import com.xabber.android.data.database.repositories.AvatarRepository;
import com.xabber.android.data.entity.AccountJid;
import com.xabber.android.data.entity.ContactJid;
import com.xabber.android.data.extension.vcard.VCardManager;
import com.xabber.android.data.log.LogManager;
import com.xabber.android.ui.OnContactChangedListener;
import com.xabber.android.ui.color.ColorManager;
import com.xabber.xmpp.avatar.UserAvatarManager;
import com.xabber.xmpp.vcardupdate.VCardUpdate;

import org.jivesoftware.smack.packet.ExtensionElement;
import org.jivesoftware.smack.packet.Presence;
import org.jivesoftware.smack.packet.Stanza;
import org.jivesoftware.smack.util.StringUtils;
import org.jxmpp.jid.BareJid;
import org.jxmpp.jid.Jid;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collections;
import java.util.HashMap;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.Map;

/**
 * Provides information about avatars (hashes and values). Store and retrieve
 * hashes from database and binary values from file system. Caches user's hashes
 * and avatar's values in memory. Handles changes in user's hashes. Requests
 * information from server when avatar for given hash don't exists locally.
 *
 * @author alexander.ivanov
 */
public class AvatarManager implements OnLoadListener, OnLowMemoryListener, OnPacketListener,
        OnConnectedListener {

    public static final String LOG_TAG = AvatarManager.class.getSimpleName();
    public static final String EMPTY_HASH = "";
    /**
     * Maximum image width / height to be loaded.
     */
    private static final int MAX_SIZE = 256;
    private static final Bitmap EMPTY_BITMAP = Bitmap.createBitmap(1, 1, Bitmap.Config.ALPHA_8);
    private static AvatarManager instance;

    private final Application application;

    private final Map<BareJid, String> XEPHashes;
    /**
     * Map with hashes for specified users.
     * <p/>
     * {@link #EMPTY_HASH} is used to store <code>null</code> values.
     */
    private final Map<Jid, String> hashes;
    private final LruCache<String, Bitmap> bitmaps = new LruCache<String, Bitmap>(
            (int) Math.min(16 * 1024 * 1024, Runtime.getRuntime().maxMemory() / 8)) {
        @Override protected int sizeOf(String key, Bitmap bitmap) {
            // Charge a minimum for negative entries as well.
            return Math.max(4096, android.os.Build.VERSION.SDK_INT >= 19
                    ? bitmap.getAllocationByteCount() : bitmap.getByteCount());
        }
    };
    private final Map<String, List<WeakReference<LayerDrawable>>> targets = new HashMap<>();
    private static final class Load {
        Runnable missing;
    }

    private final Map<String, Load> pending = new HashMap<>();
    private boolean refreshScheduled;

    private AvatarManager() {
        this.application = Application.getInstance();

        XEPHashes = new ConcurrentHashMap<>();
        hashes = new ConcurrentHashMap<>();
    }

    public static AvatarManager getInstance() {
        if (instance == null) {
            instance = new AvatarManager();
        }

        return instance;
    }

    @Override
    public void onConnected(ConnectionItem connection) {
        UserAvatarManager.getInstanceFor(connection.getConnection()).enable();
    }

    /**
     * Make {@link Bitmap} from array of bytes.
     *
     * @return Bitmap. <code>null</code> can be returned if value is invalid or
     * is <code>null</code>.
     */
    private static Bitmap makeBitmap(byte[] value) {
        if (value == null) {
            return null;
        }

        // Load only size values
        BitmapFactory.Options sizeOptions = new BitmapFactory.Options();
        sizeOptions.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(value, 0, value.length, sizeOptions);
        int longest = Math.max(sizeOptions.outWidth, sizeOptions.outHeight);
        if (longest <= 0) return null;
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = Math.max(1, Integer.highestOneBit(longest / MAX_SIZE));
        Bitmap bitmap = BitmapFactory.decodeByteArray(value, 0, value.length, options);
        if (bitmap == null) return null;
        float scale = (float) MAX_SIZE / Math.max(bitmap.getWidth(), bitmap.getHeight());
        if (scale >= 1) return bitmap;
        return Bitmap.createScaledBitmap(bitmap, Math.max(1, Math.round(bitmap.getWidth() * scale)),
                Math.max(1, Math.round(bitmap.getHeight() * scale)), true);
    }

    public static Bitmap drawableToBitmap(Drawable drawable) {
        if (drawable instanceof BitmapDrawable) {
            return ((BitmapDrawable) drawable).getBitmap();
        }

        int width = drawable.getIntrinsicWidth();
        width = width > 0 ? width : 1;
        int height = drawable.getIntrinsicHeight();
        height = height > 0 ? height : 1;

        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        drawable.setBounds(0, 0, canvas.getWidth(), canvas.getHeight());
        drawable.draw(canvas);

        return bitmap;
    }

    public static Bitmap getCircleBitmap(Bitmap bitmap) {
        if (bitmap.getWidth() != bitmap.getHeight()) {
            int min = Math.min(bitmap.getWidth(), bitmap.getHeight());
            int max = Math.max(bitmap.getWidth(), bitmap.getHeight());
            int x = bitmap.getWidth() > min ? ((max - min) / 2) : 0;
            int y = bitmap.getHeight() > min ? ((max - min) / 2) : 0;
            bitmap = Bitmap.createBitmap(bitmap, x, y, min, min);
        }
        final int size = bitmap.getWidth();
        final Bitmap output = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);

        final Canvas canvas = new Canvas(output);
        final Paint paint = new Paint();
        final Rect rect = new Rect(0, 0, size, size);
        final float r = size >> 1;

        paint.setAntiAlias(true);
        canvas.drawARGB(0, 0, 0, 0);
        paint.setColor(0xff424242);
        canvas.drawCircle(r, r, r, paint);
        paint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.SRC_IN));
        canvas.drawBitmap(bitmap, rect, rect, paint);
        return output;
    }

    public static String getAvatarHash(byte[] bytes) {
        if (bytes == null) {
            return null;
        }

        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-1");
        } catch (NoSuchAlgorithmException e) {
            return null;
        }

        digest.update(bytes);
        return StringUtils.encodeHex(digest.digest());
    }

    @Override
    public void onLoad() {
        Map<BareJid, String> hashes = AvatarRepository.getHashesMapFromRealm();
        Map<BareJid, String> XEPHashes = AvatarRepository.getPepHashesMapFromRealm();

        application.runOnUiThread(() -> {
            this.XEPHashes.putAll(XEPHashes);
            this.hashes.putAll(hashes);
            refreshContacts();
        });
    }

    private void refreshContacts() {
        refreshScheduled = false;
        for (OnContactChangedListener onContactChangedListener :
                Application.getInstance().getUIListeners(OnContactChangedListener.class)) {
            onContactChangedListener.onContactsChanged(Collections.emptyList());
        }
    }

    /**
     * Sets avatar's hash for user.
     *
     * @param hash can be <code>null</code>.
     */
    private void setHash(final BareJid jid, final String hash) {
        hashes.put(jid, hash == null ? EMPTY_HASH : hash);
        AvatarRepository.saveHashToRealm(jid, hash);
    }

    private void setXEPHash(final Jid jid, final String hash) {
        XEPHashes.put(jid.asBareJid(), hash == null ? EMPTY_HASH : hash);
        AvatarRepository.savePepHashToRealm(jid, hash);
    }

    /**
     * Get avatar's value for user.
     *
     * @return avatar's value. <code>null</code> can be returned if user has no
     * avatar or avatar doesn't exists.
     */
    private String currentHash(Jid jid) {
        String hash = getXEPHash(jid.asBareJid());
        return hash == null || hash.isEmpty() ? getHash(jid) : hash;
    }

    private Bitmap getBitmap(Jid jid) {
        return lookup(currentHash(jid), null);
    }

    // Only the bound view owns the placeholder. Recycled rows cannot receive an old image.
    private synchronized Drawable placeholder(String hash, Drawable fallback) {
        if (!pending.containsKey(hash)) return fallback;
        LayerDrawable layer = new LayerDrawable(new Drawable[]{fallback});
        layer.setId(0, android.R.id.icon);
        List<WeakReference<LayerDrawable>> list = targets.get(hash);
        if (list == null) {
            list = new ArrayList<>();
            targets.put(hash, list);
        }
        list.add(new WeakReference<>(layer));
        return layer;
    }

    private void updateTargets(String hash, Bitmap image) {
        List<WeakReference<LayerDrawable>> list = targets.remove(hash);
        if (list == null || image == null) return;
        for (WeakReference<LayerDrawable> reference : list) {
            LayerDrawable layer = reference.get();
            if (layer == null) continue;
            Drawable result = new BitmapDrawable(application.getResources(), image);
            Drawable.Callback callback = layer.getCallback();
            if (callback instanceof ImageView && ((ImageView) callback).getDrawable() == layer) {
                ((ImageView) callback).setImageDrawable(result);
            } else {
                layer.setDrawableByLayerId(android.R.id.icon, result);
                layer.invalidateSelf();
            }
        }
    }

    // One disk read per hash. A trim invalidates queued reads without recycling visible images.
    private synchronized Bitmap lookup(String hash, Runnable missing) {
        if (hash == null || hash.isEmpty()) return null;
        Bitmap cached = bitmaps.get(hash);
        if (cached != null) return cached == EMPTY_BITMAP ? null : cached;
        if (pending.containsKey(hash)) {
            if (missing != null) pending.get(hash).missing = missing;
            return null;
        }
        Load load = new Load();
        load.missing = missing;
        pending.put(hash, load);
        application.runInBackgroundUserRequest(() -> {
            synchronized (this) {
                if (pending.get(hash) != load) return;
            }
            Bitmap image = makeBitmap(AvatarStorage.getInstance().read(hash));
            application.runOnUiThread(() -> finishLoad(hash, image, load));
        });
        return null;
    }

    private synchronized void finishLoad(String hash, Bitmap image, Load load) {
        if (pending.get(hash) != load) return;
        pending.remove(hash);
        Runnable missing = load.missing;
        bitmaps.put(hash, image == null ? EMPTY_BITMAP : image);
        updateTargets(hash, image);
        if (image == null && missing != null) application.runInBackgroundUserRequest(missing);
        if (image != null && !refreshScheduled) {
            refreshScheduled = true;
            application.runOnUiThreadDelay(50, this::refreshContacts);
        }
    }

    public String getCurrentXEPHash(Jid jid) {
        return getXEPHash(jid);
    }

    public void setXEPHashAsCurrent(Jid jid, String hash) {
        setXEPHash(jid, hash);
    }

    @Nullable
    public String getHash(Jid bareAddress) {
        return hashes.get(bareAddress.asBareJid());
    }

    @Nullable
    public String getXEPHash(Jid bareAddress) {
        return XEPHashes.get(bareAddress);
    }

    /**
     * Sets avatar's value.
     */
    private void setValue(final String hash, final byte[] value) {
        if (hash == null || hash.isEmpty() || value == null) return;
        application.runInBackground(() -> {
            AvatarStorage.getInstance().write(hash, value);
            application.runOnUiThread(() -> {
                synchronized (this) {
                    bitmaps.remove(hash);
                    if (pending.containsKey(hash)) {
                        pending.remove(hash);
                        lookup(hash, null);
                    }
                }
                refreshContacts();
            });
        });
    }

    @Override
    public synchronized void onLowMemory() {
        pending.clear();
        bitmaps.evictAll();
        targets.clear();
    }

    /**
     * Gets main account's avatar.
     *
     * @return Avatar or default avatar if:
     * <ul>
     * <li>account has no avatar.</li>
     * </ul>
     */
    public Drawable getMainAccountAvatar() {
        AccountJid account = AccountManager.INSTANCE.getFirstAccount();
        if (account == null) return null;
        BareJid jid = account.getBareJid().asBareJid();
        if (getHash(jid) == null && getXEPHash(jid) == null) {
            String hash = SettingsManager.getMainAvatarHash();
            Bitmap image = "0".equals(hash) ? null : lookup(hash, null);
            if (image != null) return new BitmapDrawable(application.getResources(), image);
            return placeholder(hash, getDefaultAccountAvatar(account));
        }
        return getAccountAvatar(account);
    }

    public Drawable getAccountAvatar(AccountJid account) {
        Bitmap value = getBitmap(account.getFullJid().asBareJid());
        if (value != null) {
            return new BitmapDrawable(application.getResources(), value);
        } else {
            return placeholder(currentHash(account.getFullJid()), getDefaultAccountAvatar(account));
        }
    }

    public Drawable getAccountAvatarNoDefault(AccountJid account) {
        Bitmap value = getBitmap(account.getFullJid().asBareJid());
        if (value != null) {
            return new BitmapDrawable(application.getResources(), value);
        }
        return null;
    }

    public Drawable getAccountAvatarForSync(AccountJid account, int color) {
        Bitmap value = getBitmap(account.getFullJid().asBareJid());
        if (value != null) {
            return new BitmapDrawable(application.getResources(), value);
        } else {
            return placeholder(currentHash(account.getFullJid()), getDefaultAccountAvatarForSync(account, color));
        }
    }

    @NonNull
    public Drawable getDefaultAccountAvatar(AccountJid account) {
        String name = AccountManager.INSTANCE.getVerboseName(account);
        int color = ColorManager.getInstance().getAccountPainter().getAccountMainColor(account);
        return generateDefaultAvatar(name, color);
    }

    @NonNull
    public Drawable getDefaultAccountAvatarForSync(AccountJid account, int color) {
        String name = AccountManager.INSTANCE.getVerboseName(account);
        return generateDefaultAvatar(name, color);
    }

    public Drawable getUserAvatarForContactList(ContactJid user, String name) {
        Drawable avatar = getUserAvatar(user);
        return avatar != null ? avatar : placeholder(currentHash(user.getJid()),
                generateDefaultAvatar(user.getBareJid().toString(), name));
    }

    public Drawable getUserAvatarForVcard(ContactJid user) {
        return getUserAvatar(user);
    }

    public Drawable getRoomAvatarForContactList(ContactJid user) {
        Drawable avatar = getUserAvatar(user);
        return avatar != null ? avatar : placeholder(currentHash(user.getJid()),
                generateDefaultRoomAvatar(user.getBareJid().toString()));
    }

    public Drawable getGroupMemberAvatar(GroupMemberRealmObject member, AccountJid account) {
        String hash = member.getAvatarHash();
        String id = member.getMemberId();
        ContactJid group = member.getGroupJid();
        Bitmap image = lookup(hash, account == null ? null : () -> {
            AccountItem item = AccountManager.INSTANCE.getAccount(account);
            if (item != null && item.getConnection() != null)
                UserAvatarManager.getInstanceFor(item.getConnection())
                        .requestAvatarOfGroupchatMember(id, group, hash);
        });
        return image == null ? placeholder(hash, generateDefaultRoomAvatar(member.getBestName()))
                : new BitmapDrawable(application.getResources(), image);
    }

    /**
     * Gets bitmap with avatar for regular user.
     */
    public Bitmap getContactCircleBitmap(ContactJid user, String name) {
        return getCircleBitmap(drawableToBitmap(getUserAvatarForContactList(user, name)));
    }

    public Bitmap getGroupMemberCircleBitmap(GroupMemberRealmObject groupMember, AccountJid accountJid){
        return getCircleBitmap(drawableToBitmap(getGroupMemberAvatar(groupMember, accountJid)));
    }

    public Bitmap getAccountCircleBitmapAvatar(AccountJid accountJid) {
        return getCircleBitmap(drawableToBitmap(getAccountAvatar(accountJid)));
    }

    /**
     * Generate text-based avatar for regular user.
     */
    public Drawable generateDefaultAvatar(@NonNull String jid, @NonNull String name) {
        return generateDefaultAvatar(name, ColorGenerator.MATERIAL.getColor(jid));
    }

    /**
     * Gets avatar drawable for regular user from bitmap.
     */
    private Drawable getUserAvatar(ContactJid user) {
        Bitmap value = getBitmap(user.getJid());
        if (value != null) {
            return new BitmapDrawable(application.getResources(), value);
        }
        return null;
    }

    /**
     * Generate text-based avatar for regular user.
     */
    private Drawable generateDefaultAvatar(@NonNull String name, int color) {
        String[] words = name.split("\\s+");
        String chars = "";

        if (words.length >= 1 && words[0].length() > 0)
            chars = chars + words[0].substring(0, 1);

        if (words.length >= 2 && words[1].length() > 0)
            chars = chars + words[1].substring(0, 1);

        return TextDrawable.builder()
                .beginConfig().fontSize(60).bold().width(150).height(150).endConfig()
                .buildRound(chars.toUpperCase(), color);
    }

    /**
     * Generate text-based avatar for room.
     */
    @SuppressLint("UseCompatLoadingForDrawables")
    private Drawable generateDefaultRoomAvatar(@NonNull String jid) {
        Drawable[] layers = new Drawable[2];
        layers[0] = new ColorDrawable(ColorGenerator.MATERIAL.getColor(jid));
        layers[1] = application.getResources().getDrawable(R.drawable.ic_conference_white);

        LayerDrawable layerDrawable = new LayerDrawable(layers);
        layerDrawable.setLayerInset(1, 25, 25, 25, 30);

        return layerDrawable;
    }

    /**
     * Gets avatar for occupant in the room.
     */
    public Drawable getOccupantAvatar(ContactJid user, String nick) {
        Bitmap value = getBitmap(user.getJid());
        if (value != null) {
            return new BitmapDrawable(application.getResources(), value);
        } else {
            return placeholder(currentHash(user.getJid()), generateDefaultAvatar(nick, nick));
        }
    }

    /**
     * Avatar was received.
     */
    public void onAvatarReceived(Jid jid, String hash, byte[] value, String type) {
        if (hash != null) {
            if (type.equals("vcard")) {
                setValue(hash, value);
                setHash(jid.asBareJid(), hash);
            } else {
                //XEP-0084-avi
                setValue(hash, value);
                setXEPHash(jid, hash);
            }
            AccountJid account = AccountManager.INSTANCE.getFirstAccount();
            if (account != null && account.getBareJid().toString().equals(jid.toString()))
                SettingsManager.setMainAvatarHash(hash);
        }
    }

    public void onGroupchatMemberAvatarReceived(String hash, byte[] value) {
        if (hash != null) {
            setValue(hash, value);
        }
    }

    @Override
    public void onStanza(ConnectionItem connection, Stanza stanza) {
        if (!(stanza instanceof Presence)) {
            return;
        }

        AccountJid account = connection.getAccount();
        Presence presence = (Presence) stanza;
        if (presence.getType() == Presence.Type.error) {
            return;
        }
        for (ExtensionElement packetExtension : presence.getExtensions()) {
            if (packetExtension instanceof VCardUpdate) {
                VCardUpdate vCardUpdate = (VCardUpdate) packetExtension;
                if (vCardUpdate.isValid() && vCardUpdate.isPhotoReady()) {
                    try {
                        onPhotoReady(account, ContactJid.from(stanza.getFrom()), vCardUpdate);
                    } catch (ContactJid.ContactJidCreateException e) {
                        LogManager.exception(this, e);
                    }
                }
            }
        }
    }

    private void onPhotoReady(final AccountJid account, final ContactJid user, VCardUpdate vCardUpdate) {
        if (vCardUpdate.isEmpty()) {
            setHash(user.getJid().asBareJid(), EMPTY_HASH);
            return;
        }
        final String hash = vCardUpdate.getPhotoHash();
        if (hash == null || hash.isEmpty()) return;
        application.runInBackground(() -> {
            boolean stored = AvatarStorage.getInstance().contains(hash);
            application.runOnUiThread(() -> {
                if (stored) {
                    if (!hash.equals(getHash(user.getJid()))) {
                        setHash(user.getJid().asBareJid(), hash);
                        refreshContacts();
                    }
                } else if (SettingsManager.connectionLoadVCard()) {
                    VCardManager.getInstance().request(account, user.getJid());
                }
            });
        });
    }

    /**
     * @return Scaled bitmap to be used for shortcut.
     */
    public Bitmap createShortcutBitmap(Bitmap bitmap) {
        int size = getLauncherLargeIconSize();
        int max = Math.max(bitmap.getWidth(), bitmap.getHeight());
        if (max == size) {
            return bitmap;
        }
        double scale = ((double) size) / max;
        int width = (int) (bitmap.getWidth() * scale);
        int height = (int) (bitmap.getHeight() * scale);
        return Bitmap.createScaledBitmap(bitmap, width, height, true);
    }

    private int getLauncherLargeIconSize() {
        return HoneycombShortcutHelper.getLauncherLargeIconSize();
    }

    public Drawable getSavedMessagesAvatar(AccountJid accountJid){
        Drawable background =
                new ColorDrawable(ColorManager.getInstance().getAccountPainter().getAccountMainColor(accountJid));
        Drawable icon =
                ResourcesCompat.getDrawable(
                        Application.getInstance().getApplicationContext().getResources(),
                        R.drawable.ic_saved_messages, null
                );

        LayerDrawable result = new LayerDrawable( new Drawable[] { background, icon } );

        result.setLayerInset(1, 24, 24, 24, 24);
        return result;
    }

}
