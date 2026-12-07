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
package com.iris.platform.services;

import java.util.Objects;

import com.iris.core.dao.AccountDAO;
import com.iris.messages.PlatformMessage;
import com.iris.messages.errors.ErrorEventException;
import com.iris.messages.errors.Errors;
import com.iris.messages.model.Account;
import com.iris.messages.model.Place;
import com.iris.security.authz.AuthzUtil;

/**
 * For requests only the owner of the place's account may make, such as managing API keys or registering a hub.
 * RoleAuthorizer lets anyone with a grant at the place send them, so the handler checks the owner here.
 */
public final class AccountOwnerCheck {

   private AccountOwnerCheck() {
   }

   /**
    * @param action what the request does, for the error message: "only the account owner can [action]"
    */
   public static void requireAccountOwner(AccountDAO accountDao, Place place, PlatformMessage msg, String action) {
      if (msg.getActor() == null) {
         throw new ErrorEventException(Errors.CODE_INVALID_REQUEST, "actor is required");
      }

      Account account = accountDao.findById(place.getAccount());
      if (account == null) {
         throw new ErrorEventException(Errors.CODE_NOT_FOUND, "account not found");
      }

      if (!Objects.equals(msg.getActor().getId(), account.getOwner())) {
         throw new ErrorEventException(AuthzUtil.UNAUTHORIZED_CODE, "only the account owner can " + action);
      }
   }
}
