package com.bornfire.services;

import com.bornfire.entities.BLRS_EmailSmsParam_Entity;
import com.bornfire.entities.BLRS_LoanAccountProfile_Entity;
import com.bornfire.entities.BLRS_LoanAccountProfile_Repo;
import com.lowagie.text.Document;
import com.lowagie.text.DocumentException;
import com.lowagie.text.Element;
import com.lowagie.text.Font;
import com.lowagie.text.FontFactory;
import com.lowagie.text.Image;
import com.lowagie.text.PageSize;
import com.lowagie.text.Paragraph;
import com.lowagie.text.Phrase;
import com.lowagie.text.Rectangle;
import com.lowagie.text.pdf.ColumnText;
import com.lowagie.text.pdf.PdfContentByte;
import com.lowagie.text.pdf.PdfPCell;
import com.lowagie.text.pdf.PdfPTable;
import com.lowagie.text.pdf.PdfPageEventHelper;
import com.lowagie.text.pdf.PdfWriter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.awt.Color;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.text.DecimalFormat;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Customer-wise notice : picks one customer from blrs_loan_account_profile_tab,
 * builds the account statement PDF, a professional bank-style e-mail and an SMS.
 *
 * Used by Admin > Parameters > Email and SMS (Customer ID drop-down).
 */
@Service
public class BLRS_CustomerNoticeService {

    private static final Logger log = LoggerFactory.getLogger(BLRS_CustomerNoticeService.class);
    private static final String SIGNATURE_CID = "lrs_signature";
    private static final DateTimeFormatter DF = DateTimeFormatter.ofPattern("dd/MM/yyyy");

    private static final Color NAVY  = new Color(0x1F, 0x3A, 0x5F);
    private static final Color LIGHT = new Color(0xF1, 0xF5, 0xF9);
    private static final Color LINE  = new Color(0xCB, 0xD5, 0xE1);
    private static final Color RED   = new Color(0xB9, 0x1C, 0x1C);

    /** configurable in application.properties - nothing bank specific is hard-coded */
    @Value("${notice.bank.name:Bank of Mauritius}")            private String bankName;
    @Value("${notice.branch.name:}")                           private String branchName;
    @Value("${notice.branch.address:}")                        private String branchAddress;
    @Value("${notice.signatory.name:}")                        private String signatoryName;
    @Value("${notice.signatory.designation:Authorised Signatory}") private String designation;
    @Value("${notice.days.default:30}")                        private int daysDefault;
    @Value("${notice.days.final:15}")                          private int daysFinal;
    @Value("${notice.department:Loan Recovery Department}")    private String department;
    @Value("${notice.currency:Rs.}")                           private String cur;
    @Value("${notice.contact:}")                               private String contactLine;

    @Autowired private BLRS_LoanAccountProfile_Repo loanRepo;
    @Autowired private BLRS_ParameterService        parameterService;
    @Autowired private BLRS_EmailService            emailService;
    @Autowired private BLRS_SmsService              smsService;
    @Autowired private BLRS_NotificationService     notificationService;

    /* ---------------------------------------------------------
     *  Drop-down + details (read from DB)
     * --------------------------------------------------------- */
    public List<Map<String, String>> listCustomers() {
        List<Map<String, String>> out = new ArrayList<>();
        for (Object[] row : loanRepo.getCustomerIdNameList()) {
            Map<String, String> m = new LinkedHashMap<>();
            m.put("customerId", row[0] != null ? row[0].toString() : "");
            m.put("name", row[1] != null ? row[1].toString() : "");
            out.add(m);
        }
        return out;
    }

    public Map<String, Object> getDetails(String customerId) {
        BLRS_LoanAccountProfile_Entity l = find(customerId);
        if (l == null) return null;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("customerId", s(l.getCustomerId()));
        m.put("borrowerName", s(l.getBorrowerName()));
        m.put("accountNumber", s(l.getAccountNumber()));
        m.put("scheme", s(l.getScheme()));
        m.put("emailId", s(l.getEmailId()));
        m.put("mobileNo", s(l.getMobileNo()));
        m.put("mailingAddress", s(l.getMailingAddress()));
        m.put("loanAmount", money(l.getLoanAmountApplied()));
        m.put("outstanding", money(l.getLoanOutstandingBalance()));
        m.put("capitalArrears", money(l.getLoanCapitalArrears()));
        m.put("interestArrears", money(l.getLoanInterestArrears()));
        m.put("totalArrears", money(totalArrears(l)));
        m.put("monthsInArrears", l.getNumberOfMonthsInArrears() != null ? l.getNumberOfMonthsInArrears().toString() : "-");
        return m;
    }

    private BLRS_LoanAccountProfile_Entity find(String customerId) {
        if (!StringUtils.hasText(customerId)) return null;
        return loanRepo.findByCustomerId(customerId.trim());
    }

    /* ---------------------------------------------------------
     *  Send (called by the controller)
     * --------------------------------------------------------- */
    /** @return message starting with SUCCESS / FAILED */
    public String sendEmail(String customerId, String loginUser) {
        BLRS_LoanAccountProfile_Entity l = find(customerId);
        if (l == null) return "FAILED: Customer " + customerId + " not found.";
        if (!StringUtils.hasText(l.getEmailId())) return "FAILED: No email id is stored for customer " + customerId + ".";

        BLRS_EmailSmsParam_Entity p = parameterService.getEmailSms();
        byte[] sig = null;   // signature image intentionally not used

        String subject = subjectLine(l);
        String attName = "Loan_Account_Statement_" + safeFile(l.getAccountNumber()) + ".pdf";

        String err;
        try {
            byte[] pdf = buildPdf(l, p, sig);
            String html = buildEmailHtml(l, p, sig != null);
            err = emailService.send(p, l.getEmailId().trim(), subject, html, sig, SIGNATURE_CID, pdf, attName);
        } catch (Exception e) {
            log.error("Customer notice e-mail failed for {}", customerId, e);
            err = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
        }
        notificationService.writeAudit("EMAIL", "NOTICE", l.getAccountNumber(), l.getCustomerId(),
                l.getEmailId(), subject, err, attName, loginUser);
        return err == null ? "SUCCESS: Email with PDF attachment sent to " + l.getEmailId().trim()
                           : "FAILED: " + err;
    }

    public String sendSms(String customerId, String loginUser) {
        BLRS_LoanAccountProfile_Entity l = find(customerId);
        if (l == null) return "FAILED: Customer " + customerId + " not found.";
        if (!StringUtils.hasText(l.getMobileNo())) return "FAILED: No mobile number is stored for customer " + customerId + ".";

        BLRS_EmailSmsParam_Entity p = parameterService.getEmailSms();
        String text = buildSmsText(l);
        String err = smsService.send(p, l.getMobileNo(), text);
        notificationService.writeAudit("SMS", "NOTICE", l.getAccountNumber(), l.getCustomerId(),
                l.getMobileNo(), text, err, null, loginUser);
        return err == null ? "SUCCESS: SMS sent to " + l.getMobileNo().trim() : "FAILED: " + err;
    }

    /** PDF for preview / download. */
    public byte[] previewPdf(String customerId) throws DocumentException {
        BLRS_LoanAccountProfile_Entity l = find(customerId);
        if (l == null) return null;
        BLRS_EmailSmsParam_Entity p = parameterService.getEmailSms();
        return buildPdf(l, p, null);
    }

    /* ---------------------------------------------------------
     *  Dynamic content helpers (everything comes from the customer row)
     * --------------------------------------------------------- */
    /** "Reminder 2" / "Overdue Notice" - decided by the data, not hard-coded */
    private String stage(BLRS_LoanAccountProfile_Entity l) {
        return StringUtils.hasText(l.getReminderNumber()) ? l.getReminderNumber().trim() : "Overdue Notice";
    }

    private boolean hasArrears(BLRS_LoanAccountProfile_Entity l) {
        BigDecimal t = totalArrears(l);
        return t != null && t.signum() > 0;
    }

    private long daysPastDue(BLRS_LoanAccountProfile_Entity l) {
        if (l.getOverdueRecordDate() == null) return -1;
        long d = ChronoUnit.DAYS.between(l.getOverdueRecordDate(), LocalDate.now());
        return d > 0 ? d : -1;
    }

    private String subjectLine(BLRS_LoanAccountProfile_Entity l) {
        return stage(l) + " - Loan Account " + s(l.getAccountNumber());
    }

    private String reference(BLRS_LoanAccountProfile_Entity l) {
        return "BLRS/" + s(l.getCustomerId()) + "/" + LocalDate.now().format(DateTimeFormatter.ofPattern("yyyyMMdd"));
    }

    /** One short, data-driven sentence used by the e-mail and the PDF. */
    private String summarySentence(BLRS_LoanAccountProfile_Entity l) {
        StringBuilder sb = new StringBuilder();
        if (hasArrears(l)) {
            sb.append("Our records show that ").append(cur).append(" ").append(money(totalArrears(l)))
              .append(" is overdue on your loan account ").append(s(l.getAccountNumber()));
            if (l.getNumberOfMonthsInArrears() != null && l.getNumberOfMonthsInArrears() > 0) {
                sb.append(", with ").append(l.getNumberOfMonthsInArrears()).append(" month(s) in arrears");
            }
            long d = daysPastDue(l);
            if (d > 0) sb.append(" (").append(d).append(" days past due)");
            sb.append(".");
        } else {
            sb.append("Please find the current status of your loan account ").append(s(l.getAccountNumber())).append(".");
        }
        return sb.toString();
    }

    private void add(List<String[]> list, String k, String v) {
        if (StringUtils.hasText(v)) list.add(new String[] { k, v });
    }

    /** Charges other than principal and interest = total arrears - (principal + interest). Never negative. */
    private BigDecimal otherCharges(BLRS_LoanAccountProfile_Entity l) {
        BigDecimal cap = l.getLoanCapitalArrears() != null ? l.getLoanCapitalArrears() : BigDecimal.ZERO;
        BigDecimal in  = l.getLoanInterestArrears() != null ? l.getLoanInterestArrears() : BigDecimal.ZERO;
        BigDecimal o = totalArrears(l).subtract(cap).subtract(in);
        return o.signum() > 0 ? o : BigDecimal.ZERO;
    }

    /** Final-stage reminders get the shorter payment window. */
    private int paymentDays(BLRS_LoanAccountProfile_Entity l) {
        String r = s(l.getReminderNumber()).toUpperCase();
        boolean fin = r.contains("FINAL") || r.contains("3");
        int d = fin ? daysFinal : daysDefault;
        return d > 0 ? d : (fin ? 15 : 30);
    }

    private boolean previousRemindersSent(BLRS_LoanAccountProfile_Entity l) {
        return StringUtils.hasText(l.getReminderNumber())
            || (l.getReminderSlNo() != null && l.getReminderSlNo() > 0);
    }

    private String branchLine() {
        StringBuilder sb = new StringBuilder(bankName);
        if (StringUtils.hasText(branchName))    sb.append(", ").append(branchName.trim());
        if (StringUtils.hasText(branchAddress)) sb.append(", ").append(branchAddress.trim());
        return sb.toString();
    }

    private String signatory(BLRS_EmailSmsParam_Entity p) {
        if (p != null && StringUtils.hasText(p.getSignature_name())) return p.getSignature_name().trim();
        return s(signatoryName);
    }

    private boolean positive(BigDecimal v) { return v != null && v.signum() > 0; }

    private String guarantorNames(BLRS_LoanAccountProfile_Entity l) {
        List<String> n = new ArrayList<>();
        if (StringUtils.hasText(l.getGuarantor1Name())) n.add(l.getGuarantor1Name().trim());
        if (StringUtils.hasText(l.getGuarantor2Name())) n.add(l.getGuarantor2Name().trim());
        return String.join(", ", n);
    }

    /* ---------------------------------------------------------
     *  SMS text
     * --------------------------------------------------------- */
    private String buildSmsText(BLRS_LoanAccountProfile_Entity l) {
        StringBuilder sb = new StringBuilder();
        sb.append("Dear ").append(s(l.getBorrowerName())).append(", ");
        if (hasArrears(l)) {
            sb.append("your loan a/c ").append(s(l.getAccountNumber()))
              .append(" has an overdue of ").append(cur).append(" ").append(money(totalArrears(l)))
              .append(". Please pay at the earliest. ");
        } else {
            sb.append("please check the status of your loan a/c ").append(s(l.getAccountNumber())).append(". ");
        }
        sb.append("Details sent to your registered email. - ").append(bankName);
        return sb.toString();
    }

    /* ---------------------------------------------------------
     *  E-mail body (bank recovery-notice format)
     * --------------------------------------------------------- */
    private String buildEmailHtml(BLRS_LoanAccountProfile_Entity l, BLRS_EmailSmsParam_Entity p, boolean unused) {
        StringBuilder sb = new StringBuilder();
        String P = "<p style=\"margin:0 0 12px 0;\">";
        sb.append("<div style=\"font-family:'Segoe UI',Arial,sans-serif;font-size:14px;color:#1e293b;line-height:1.6;max-width:640px;\">");

        sb.append(P).append("Dear ").append(esc(l.getBorrowerName())).append(",</p>");

        sb.append(P).append("This email is being sent on behalf of <b>").append(esc(branchLine()))
          .append("</b>, regarding the overdue payments in your Loan Account No. <b>")
          .append(esc(l.getAccountNumber())).append("</b>.</p>");

        if (previousRemindersSent(l)) {
            sb.append(P).append("Despite previous reminders, the overdue amount remains unpaid.</p>");
        }

        sb.append(P).append("As of ").append(LocalDate.now().format(DF)).append(", the total outstanding amount is <b>")
          .append(esc(cur)).append(" ").append(money(totalArrears(l))).append("</b>, comprising:</p>");

        sb.append("<ul style=\"margin:0 0 12px 0;padding-left:22px;\">");
        sb.append("<li>Overdue Principal: ").append(esc(cur)).append(" ").append(money(l.getLoanCapitalArrears())).append("</li>");
        sb.append("<li>Interest: ").append(esc(cur)).append(" ").append(money(l.getLoanInterestArrears())).append("</li>");
        if (otherCharges(l).signum() > 0) {
            sb.append("<li>Other Charges: ").append(esc(cur)).append(" ").append(money(otherCharges(l))).append("</li>");
        }
        sb.append("</ul>");

        sb.append(P).append("You are requested to clear the outstanding amount within <b>").append(paymentDays(l))
          .append(" days</b> from the receipt of this email to avoid further recovery action.</p>");
        sb.append(P).append("Please quote your loan account number when making the payment.</p>");

        if (StringUtils.hasText(contactLine)) {
            sb.append(P).append("For assistance, contact ").append(esc(contactLine)).append(".</p>");
        }

        sb.append("<p style=\"margin:16px 0 0 0;\">Regards,<br/><br/>");
        if (StringUtils.hasText(signatory(p))) sb.append("<b>").append(esc(signatory(p))).append("</b><br/>");
        if (StringUtils.hasText(designation))  sb.append(esc(designation)).append("<br/>");
        sb.append(esc(bankName)).append("<br/>");
        if (StringUtils.hasText(branchName))   sb.append(esc(branchName)).append("<br/>");
        if (StringUtils.hasText(contactLine))  sb.append(esc(contactLine)).append("<br/>");
        sb.append("</p>");

        sb.append("<p style=\"margin:16px 0 0 0;padding-top:10px;border-top:1px solid #e2e8f0;font-size:13px;\">")
          .append("<b>Attachment:</b> Loan Account Statement / Overdue Summary</p>");

        if (p != null && StringUtils.hasText(p.getFooter_text())) {
            sb.append("<div style=\"font-size:12px;color:#64748b;margin-top:10px;\">").append(esc(p.getFooter_text())).append("</div>");
        }
        sb.append("</div>");
        return sb.toString();
    }

    /* ---------------------------------------------------------
     *  PDF - Statement of Account (iText 2.1.7, already in the project)
     * --------------------------------------------------------- */
    private byte[] buildPdf(BLRS_LoanAccountProfile_Entity l, BLRS_EmailSmsParam_Entity p, byte[] ignoredSig)
            throws DocumentException {

        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        Document doc = new Document(PageSize.A4, 48, 48, 40, 54);
        PdfWriter w = PdfWriter.getInstance(doc, bos);
        w.setPageEvent(new FooterEvent(contactLine, p != null ? p.getFooter_text() : null));
        doc.open();

        Font fBank  = FontFactory.getFont(FontFactory.HELVETICA, 18, Font.BOLD, NAVY);
        Font fTitle = FontFactory.getFont(FontFactory.HELVETICA, 12, Font.BOLD, Color.BLACK);
        Font fIt    = FontFactory.getFont(FontFactory.HELVETICA, 9.5f, Font.ITALIC, Color.DARK_GRAY);
        Font fH     = FontFactory.getFont(FontFactory.HELVETICA, 11, Font.BOLD, NAVY);
        Font fBold  = FontFactory.getFont(FontFactory.HELVETICA, 10, Font.BOLD, Color.BLACK);
        Font fNorm  = FontFactory.getFont(FontFactory.HELVETICA, 10, Font.NORMAL, Color.BLACK);
        Font fWhite = FontFactory.getFont(FontFactory.HELVETICA, 10, Font.BOLD, Color.WHITE);
        Font fSmall = FontFactory.getFont(FontFactory.HELVETICA, 9, Font.NORMAL, Color.DARK_GRAY);

        String today = LocalDate.now().format(DF);
        String noticeDate = l.getReminderDate() != null ? l.getReminderDate().format(DF) : today;

        Paragraph bank = new Paragraph(bankName.toUpperCase(), fBank);
        bank.setAlignment(Element.ALIGN_CENTER);
        doc.add(bank);

        Paragraph title = new Paragraph("LOAN RECOVERY \u2013 STATEMENT OF ACCOUNT", fTitle);
        title.setAlignment(Element.ALIGN_CENTER);
        title.setSpacingBefore(4);
        doc.add(title);

        Paragraph sub = new Paragraph("Supporting Statement to Recovery Notice", fIt);
        sub.setAlignment(Element.ALIGN_CENTER);
        sub.setSpacingAfter(2);
        doc.add(sub);

        PdfPTable rule = new PdfPTable(1);
        rule.setWidthPercentage(100);
        PdfPCell rc = new PdfPCell(new Phrase(" ", fSmall));
        rc.setBorder(Rectangle.BOTTOM);
        rc.setBorderColor(NAVY);
        rc.setBorderWidth(1.5f);
        rc.setPadding(0);
        rule.addCell(rc);
        doc.add(rule);

        Paragraph intro = new Paragraph("\u201CThis statement provides the details of the loan account and the outstanding dues payable by the "
                + "borrower in respect of Loan Account No. " + s(l.getAccountNumber()) + ", maintained with " + bankName
                + ", as of " + today + ", in connection with the recovery notice issued.\u201D", fNorm);
        intro.setAlignment(Element.ALIGN_JUSTIFIED);
        intro.setSpacingBefore(12);
        doc.add(intro);

        // ---- Borrower details
        Paragraph h1 = new Paragraph("Borrower Details", fH);
        h1.setSpacingBefore(14);
        h1.setSpacingAfter(4);
        doc.add(h1);

        PdfPTable bt = new PdfPTable(new float[] { 38, 62 });
        bt.setWidthPercentage(100);
        bt.addCell(head("Field", fWhite, Element.ALIGN_LEFT));
        bt.addCell(head("Details", fWhite, Element.ALIGN_LEFT));
        List<String[]> rows = new ArrayList<>();
        add(rows, "Borrower Name", s(l.getBorrowerName()));
        add(rows, "Co-Borrower / Guarantor", guarantorNames(l));
        add(rows, "Loan Account Number", s(l.getAccountNumber()));
        add(rows, "Loan Type", s(l.getScheme()));
        add(rows, "Branch", s(branchName));
        add(rows, "Notice Date", noticeDate);
        for (String[] r : rows) {
            bt.addCell(cell(r[0], fBold, LIGHT));
            bt.addCell(cell(r[1], fNorm, null));
        }
        doc.add(bt);

        // ---- Statement of account
        Paragraph h2 = new Paragraph("Statement of Account & Outstanding Dues", fH);
        h2.setSpacingBefore(16);
        h2.setSpacingAfter(4);
        doc.add(h2);

        PdfPTable st = new PdfPTable(new float[] { 62, 38 });
        st.setWidthPercentage(100);
        st.addCell(head("Particulars", fWhite, Element.ALIGN_LEFT));
        st.addCell(head("Amount (" + cur + ")", fWhite, Element.ALIGN_RIGHT));
        amt(st, "Principal Sanctioned", l.getLoanAmountApplied(), fNorm, null);
        amt(st, "Total Amount Repaid", l.getPaymentsReceived(), fNorm, null);
        amt(st, "Principal Balance Due", l.getLoanOutstandingBalance(), fNorm, null);
        amt(st, "Accrued Interest", l.getLoanInterestArrears(), fNorm, null);
        amt(st, "Penal / Other Charges", otherCharges(l), fNorm, null);
        Font fTot = FontFactory.getFont(FontFactory.HELVETICA, 11, Font.BOLD, RED);
        amt(st, "Total Outstanding Amount", totalArrears(l), fTot, new Color(0xFE, 0xF2, 0xF2));
        doc.add(st);

        Paragraph sd = new Paragraph();
        sd.setSpacingBefore(10);
        sd.add(new Phrase("Statement Date: ", fBold));
        sd.add(new Phrase(today, fNorm));
        doc.add(sd);

        Paragraph note = new Paragraph("The above outstanding amount has been calculated based on the loan account records maintained "
                + "by the Bank as of the statement date. Applicable interest and charges are considered in accordance with the "
                + "terms and conditions of the loan agreement.", fNorm);
        note.setAlignment(Element.ALIGN_JUSTIFIED);
        note.setSpacingBefore(8);
        doc.add(note);

        // ---- Prepared / authorised
        Paragraph prep = new Paragraph();
        prep.setSpacingBefore(18);
        prep.add(new Phrase("Prepared By: ", fBold));
        prep.add(new Phrase(StringUtils.hasText(branchName) ? bankName + " \u2013 " + branchName.trim() : bankName, fNorm));
        doc.add(prep);

        String sg = signatory(p);
        String authBy = (StringUtils.hasText(sg) ? sg + ", " : "") + s(designation);
        Paragraph auth = new Paragraph();
        auth.setSpacingBefore(4);
        auth.add(new Phrase("Authorized By: ", fBold));
        auth.add(new Phrase(authBy, fNorm));
        doc.add(auth);

        // seal / signature box (blank - to be stamped and signed)
        PdfPTable seal = new PdfPTable(1);
        seal.setWidthPercentage(45);
        seal.setHorizontalAlignment(Element.ALIGN_RIGHT);
        seal.setSpacingBefore(14);
        PdfPCell sc = new PdfPCell(new Phrase("Bank Seal / Authorized Signature", fSmall));
        sc.setFixedHeight(64);
        sc.setHorizontalAlignment(Element.ALIGN_CENTER);
        sc.setVerticalAlignment(Element.ALIGN_BOTTOM);
        sc.setBorderColor(LINE);
        seal.addCell(sc);
        doc.add(seal);

        doc.close();
        return bos.toByteArray();
    }

    private PdfPCell head(String txt, Font f, int align) {
        PdfPCell c = new PdfPCell(new Phrase(txt, f));
        c.setBackgroundColor(NAVY);
        c.setBorderColor(NAVY);
        c.setPadding(5);
        c.setHorizontalAlignment(align);
        return c;
    }

    private void amt(PdfPTable t, String label, BigDecimal v, Font f, Color bg) {
        PdfPCell k = cell(label, f, bg != null ? bg : LIGHT);
        PdfPCell a = cell(money(v), f, bg);
        a.setHorizontalAlignment(Element.ALIGN_RIGHT);
        t.addCell(k);
        t.addCell(a);
    }

    private PdfPCell plain(String txt, Font f, int align) {
        PdfPCell c = new PdfPCell(new Phrase(txt, f));
        c.setBorder(Rectangle.NO_BORDER);
        c.setHorizontalAlignment(align);
        c.setPadding(0);
        return c;
    }

    private PdfPCell cell(String txt, Font f, Color bg) {
        PdfPCell c = new PdfPCell(new Phrase(txt, f));
        c.setPadding(3.5f);
        c.setBorderColor(LINE);
        if (bg != null) c.setBackgroundColor(bg);
        return c;
    }

    /** footer text + page number on every page */
    private static class FooterEvent extends PdfPageEventHelper {
        private final String contact;
        private final String footer;
        FooterEvent(String contact, String footer) { this.contact = contact; this.footer = footer; }

        @Override
        public void onEndPage(PdfWriter writer, Document document) {
            PdfContentByte cb = writer.getDirectContent();
            Font f = FontFactory.getFont(FontFactory.HELVETICA, 8, Font.NORMAL, Color.GRAY);
            float x = (document.left() + document.right()) / 2;
            float y = document.bottom() - 12;
            if (contact != null && !contact.trim().isEmpty()) {
                ColumnText.showTextAligned(cb, Element.ALIGN_CENTER, new Phrase(contact.trim(), f), x, y, 0);
                y -= 11;
            }
            if (footer != null && !footer.trim().isEmpty()) {
                ColumnText.showTextAligned(cb, Element.ALIGN_CENTER, new Phrase(footer.trim(), f), x, y, 0);
                y -= 11;
            }
            ColumnText.showTextAligned(cb, Element.ALIGN_CENTER,
                    new Phrase("This is a system generated document and does not require a signature.", f), x, y, 0);
        }
    }

    /* ---------------------------------------------------------
     *  helpers
     * --------------------------------------------------------- */
    private BigDecimal totalArrears(BLRS_LoanAccountProfile_Entity l) {
        if (l.getTotalArrears() != null) return l.getTotalArrears();
        BigDecimal cap = l.getLoanCapitalArrears() != null ? l.getLoanCapitalArrears() : BigDecimal.ZERO;
        BigDecimal in  = l.getLoanInterestArrears() != null ? l.getLoanInterestArrears() : BigDecimal.ZERO;
        return cap.add(in);
    }

    private String money(BigDecimal v) {
        if (v == null) return "0.00";
        return new DecimalFormat("#,##0.00").format(v);
    }

    private String date(LocalDate d) { return d != null ? d.format(DF) : "-"; }
    private String s(String v)       { return v == null ? "" : v.trim(); }
    private String safeFile(String v) { return v == null ? "customer" : v.replaceAll("[^A-Za-z0-9_-]", "_"); }

    private String esc(String v) {
        if (v == null) return "";
        return v.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }
}
