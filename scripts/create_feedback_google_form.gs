/**
 * Kotatsu-Redo (Fork) — Auto-Submitting Google Form + Google Sheet Backend
 *
 * SETUP (takes ~30 seconds, completely free):
 * 1. Open https://script.google.com/ -> "New project".
 * 2. Delete placeholder code and paste this entire file.
 * 3. Select `createKotatsuFeedbackForm` at the top and click "Run" (authorize once).
 *    -> This creates your Google Form + Google Sheet + Screenshot Drive folder
 *       and saves their IDs automatically.
 * 4. Click "Deploy" (top right) -> "New deployment":
 *    - Type: "Web app"
 *    - Execute as: "Me"
 *    - Who has access: "Anyone"
 *    -> Click "Deploy" and copy the Web App URL:
 *       https://script.google.com/macros/s/XXXXX/exec
 * 5. In the app -> Settings -> App Review & Bug Report ->
 *    paste that URL into "Google Form / Sheet URL" and tap "Save URL".
 *
 * Now whenever a user taps "Send Report" in the app, the review or bug report
 * (and optional screenshot!) is AUTOMATICALLY saved into your Google Sheet!
 */

function createKotatsuFeedbackForm() {
  var props = PropertiesService.getScriptProperties();

  // 1. Create Google Sheet for all submissions (both Form & direct App POSTs)
  var sheet = SpreadsheetApp.create('Kotatsu-Redo Feedback & Bug Reports');
  var tab = sheet.getActiveSheet();
  tab.setName('Submissions');
  tab.appendRow([
    'Timestamp',
    'Source',
    'Type',
    'Rating (1-5)',
    'Category / Area',
    'Severity',
    'Title / Summary',
    'Message / Steps',
    'Screenshot Link',
    'App Version',
    'Device Info'
  ]);
  tab.setFrozenRows(1);

  // 2. Create Google Form linked to the same Spreadsheet (optional browser link)
  var form = FormApp.create('Kotatsu-Redo (Fork) — App Review & Bug Report');
  form.setDescription(
    'Submit an app review, feature suggestion, or bug report for Kotatsu-Redo (Fork).'
  );
  form.setCollectEmail(false);
  form.setProgressBar(true);

  var typeItem = form.addMultipleChoiceItem().setTitle('Type').setRequired(true);
  var reviewSection = form.addPageBreakItem().setTitle('App Review');
  form.addScaleItem().setTitle('Overall Rating').setBounds(1, 5).setLabels('Poor', 'Excellent').setRequired(true);
  form.addMultipleChoiceItem().setTitle('Category').setChoiceValues([
    'Overall', 'UI / Design', 'Speed', 'Sources', 'Reader', 'AI Features', 'PC Sync'
  ]);
  form.addParagraphTextItem().setTitle('Your Review / Suggestions');

  var bugSection = form.addPageBreakItem().setTitle('Bug Report');
  form.addMultipleChoiceItem().setTitle('Severity').setChoiceValues(['Low', 'Medium', 'High', 'Crash']).setRequired(true);
  form.addMultipleChoiceItem().setTitle('Affected Screen / Feature').setChoiceValues([
    'Home / Discover', 'Browse / Search', 'Reader', 'Downloads', 'AI Studio', 'PC Sync', 'Settings', 'Other'
  ]).setRequired(true);
  form.addTextItem().setTitle('Bug Summary').setRequired(true);
  form.addParagraphTextItem().setTitle('Steps to Reproduce & Details').setRequired(true);
  form.addTextItem().setTitle('Screenshot Link (Optional)');

  var deviceSection = form.addPageBreakItem().setTitle('Device Info (Optional)');
  form.addTextItem().setTitle('App Version');
  form.addParagraphTextItem().setTitle('Device & OS Info');

  typeItem.setChoices([
    typeItem.createChoice('App Review', reviewSection),
    typeItem.createChoice('Bug Report', bugSection)
  ]);
  reviewSection.setGoToPage(deviceSection);
  bugSection.setGoToPage(deviceSection);

  form.setDestination(FormApp.DestinationType.SPREADSHEET, sheet.getId());

  // 3. Create Drive folder for optional screenshots uploaded directly from the app
  var folder = DriveApp.createFolder('Kotatsu-Redo Bug Screenshots');

  props.setProperty('SHEET_ID', sheet.getId());
  props.setProperty('FORM_ID', form.getId());
  props.setProperty('SCREENSHOT_FOLDER_ID', folder.getId());

  Logger.log('====================================================');
  Logger.log('Google Sheet URL:        ' + sheet.getUrl());
  Logger.log('Google Form URL (web):   ' + form.getPublishedUrl());
  Logger.log('Google Form Edit URL:    ' + form.getEditUrl());
  Logger.log('Screenshot Folder URL:   ' + folder.getUrl());
  Logger.log('Next: Click Deploy -> New deployment -> Web app (Anyone)');
  Logger.log('and paste the .../exec URL into the app Settings!');
  Logger.log('====================================================');
}

/**
 * Direct automatic endpoint called by the Android app when user taps "Send Report".
 */
function doPost(e) {
  try {
    var props = PropertiesService.getScriptProperties();
    var sheetId = props.getProperty('SHEET_ID');
    if (!sheetId) {
      return jsonResponse({ ok: false, error: 'Run createKotatsuFeedbackForm() first.' });
    }

    var body = JSON.parse((e && e.postData && e.postData.contents) ? e.postData.contents : '{}');
    var screenshotUrl = '';

    // Optional screenshot upload (base64 JPEG from app, capped ~4 MB)
    if (body.screenshotBase64 && body.screenshotBase64.length > 0 && body.screenshotBase64.length < 6000000) {
      var folderId = props.getProperty('SCREENSHOT_FOLDER_ID');
      var folder = folderId ? DriveApp.getFolderById(folderId) : DriveApp.getRootFolder();
      var decoded = Utilities.base64Decode(body.screenshotBase64);
      var fileName = 'bug_' + new Date().getTime() + '.jpg';
      var blob = Utilities.newBlob(decoded, 'image/jpeg', fileName);
      var file = folder.createFile(blob);
      file.setSharing(DriveApp.Access.ANYONE_WITH_LINK, DriveApp.Permission.VIEW);
      screenshotUrl = file.getUrl();
    }

    var sheet = SpreadsheetApp.openById(sheetId).getSheetByName('Submissions')
      || SpreadsheetApp.openById(sheetId).getSheets()[0];

    sheet.appendRow([
      new Date(),
      'Android App',
      String(body.type || ''),
      body.rating ? String(body.rating) : '',
      String(body.categoryOrArea || ''),
      String(body.severity || ''),
      String(body.title || ''),
      String(body.message || ''),
      screenshotUrl,
      String(body.appVersion || ''),
      String(body.deviceInfo || '')
    ]);

    return jsonResponse({ ok: true, screenshotUrl: screenshotUrl });
  } catch (err) {
    return jsonResponse({ ok: false, error: String(err) });
  }
}

function doGet() {
  return jsonResponse({ ok: true, service: 'Kotatsu-Redo Feedback Endpoint' });
}

function jsonResponse(obj) {
  return ContentService
    .createTextOutput(JSON.stringify(obj))
    .setMimeType(ContentService.MimeType.JSON);
}
