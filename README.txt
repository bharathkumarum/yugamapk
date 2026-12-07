YUGAM CRM - ANDROID APP (version 2)
===================================
This folder is the Android app. GitHub builds the APK for you for free.

What the app does
  - Logs every call (incoming, outgoing, missed) to your CRM at crm.yugamrealestate.com
  - Right after a call, opens "Who was this call with?" - Seller / Buyer / Dealer / Unwanted
  - Finds the phone's own call recording and uploads it to the CRM
  - Shows "Property match found" when a seller's property fits a buyer
  - Opens the full CRM inside the app (calls, contacts, visits, WhatsApp follow-ups, reports)

BEFORE BUILDING
  Open  app/src/main/res/values/config.xml  and check:
   - app_name : name under the app icon
   - app_url  : your CRM address, e.g. https://crm.yugamrealestate.com/

BUILD ON GITHUB (no software needed)
  1. Open your repository  github.com/bharathkumarum/realty-crm-app
  2. Add file -> Upload files -> drag ALL files and folders of this project in -> Commit changes
     (the old "google-sheet" folder is no longer used; you can delete it)
  3. Open the "Actions" tab -> "Build APK" -> wait about 5 minutes for the green tick
  4. Open the "Releases" section on the repository page -> "Yugam CRM app" -> tap RealtyCRM.apk
  5. Send the APK to each phone (WhatsApp / Drive) and install it

IMPORTANT: uninstall the old "Realty CRM" app first. Each GitHub build uses a new test signing key,
so Android will not install a new build over an old one - uninstall, then install.

FIRST OPEN ON EACH PHONE
  1. Enter the CRM address, the employee's mobile number and password -> Log in
  2. Allow: Call logs, Phone, Music and audio (recordings), Notifications
  3. In the app's settings screen, tap "Allow pop-up after calls" and switch it on
  4. Phone Settings -> Apps -> Yugam CRM -> Battery -> Unrestricted
  5. Turn on call recording in the phone's own Phone app (Settings -> Record calls -> All calls)
