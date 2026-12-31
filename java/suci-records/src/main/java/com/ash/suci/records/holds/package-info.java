// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
/**
 * Legal holds (S17 §3; the s17-records lane). A hold is judged inside the transaction that destroys, from the open matters themselves (the
 * schema's card_held), never from a list a job keeps. A matter is read only with hold.manage or audit.read.
 */
package com.ash.suci.records.holds;
