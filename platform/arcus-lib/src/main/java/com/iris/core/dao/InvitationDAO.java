/*
 * Copyright 2019 Arcus Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.iris.core.dao;

import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import com.iris.messages.type.Invitation;

public interface InvitationDAO {

   /**
    * An invitee email the way invitations store it and compare it: trimmed, and lowercased in the
    * root locale so the server's locale can't change it.
    */
   static String normalizeEmail(String email) {
      return email == null ? null : email.trim().toLowerCase(Locale.ROOT);
   }

   Invitation insert(Invitation invitation);

   /**
    * Accepts an invitation if it is still pending, in one conditional write (a lightweight
    * transaction at SERIAL consistency). Of any accepts that race on one code, in any datacenter,
    * only one claims it, and an invitation cancelled, rejected or expired in the meantime stays
    * that way. Grant access only after a successful claim.
    * <p>
    * A failed write can still commit afterwards, so on a failure this tries to undo the claim
    * before rethrowing. That settles a failure Cassandra reports, such as a CAS write timeout: the
    * claim ends up undone, or never happens. After a driver timeout or a lost connection it may
    * not: the claim can reach Cassandra after the undo has found nothing to undo, and the
    * invitation is then used with nothing granted.
    *
    * @param invitation the invitation as read, for its code, place, invitee and creation time
    * @param inviteeId the person accepting it, or null to leave the invitee it was sent to
    * @return when it was accepted, which {@link #unclaim} needs, or null if it wasn't pending
    */
   Date claim(Invitation invitation, UUID inviteeId);

   /**
    * Puts back an invitation claimed at the given time, for when granting access failed after the
    * claim. Does nothing if that claim no longer stands, for example if the invitation was
    * cancelled since. The time is all that identifies the claim, to the millisecond, so a claim
    * made in the same millisecond by another accept of the same code looks the same.
    *
    * @return whether the invitation was put back
    */
   boolean unclaim(Invitation invitation, Date claimed);

   void reject(String code, String reason);
   Invitation find(String code);
   List<Invitation> pendingForInvitee(UUID inviteeId);
   List<Invitation> listForPlace(UUID placeId);
   void cancel(Invitation invitation);
}

